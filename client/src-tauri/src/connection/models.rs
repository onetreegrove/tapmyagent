use super::*;

const UNAVAILABLE: &str = "当前设备或引擎不支持模型选择，请刷新";
const INVALID: &str = "模型或推理强度不可用，请重新选择";
const BAD_LIST: &str = "模型目录不完整，请重新加载";

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Selection {
    model: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    effort: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Model {
    model: String,
    name: String,
    is_default: bool,
    efforts: Vec<String>,
    input_modalities: Vec<String>,
}

fn agy_id(s: &str) -> bool {
    (1..=128).contains(&s.len())
        && s.as_bytes()[0].is_ascii_alphanumeric()
        && s.bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"_.:-".contains(&c))
}

fn parse(engine: Engine, row: &Value) -> Option<Model> {
    if row["hidden"] == true {
        return None;
    }
    let id = row["model"].as_str()?;
    if id.is_empty()
        || id.len() > 256
        || id.chars().any(|c| c.is_control() || c.is_whitespace())
        || (engine == Engine::Agy && !agy_id(id))
    {
        return None;
    }
    let mut efforts = Vec::new();
    if engine == Engine::Codex {
        for entry in row["supportedReasoningEfforts"]
            .as_array()
            .into_iter()
            .flatten()
        {
            if let Some(v) = entry["reasoningEffort"].as_str().filter(|v| {
                !v.is_empty()
                    && v.len() <= 48
                    && v.bytes()
                        .all(|c| c.is_ascii_alphanumeric() || b"-_".contains(&c))
            }) {
                if !efforts.iter().any(|e| e == v) {
                    efforts.push(v.to_owned());
                }
            }
        }
    }
    Some(Model {
        model: id.to_owned(),
        name: row["displayName"]
            .as_str()
            .filter(|v| !v.trim().is_empty() && v.len() <= 256 && !v.chars().any(char::is_control))
            .unwrap_or(id)
            .to_owned(),
        is_default: row["isDefault"] == true,
        efforts,
        input_modalities: row["inputModalities"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .filter(|s| matches!(*s, "image" | "audio" | "text"))
            .map(str::to_owned)
            .collect(),
    })
}

pub(super) fn validate_media(
    models: &[Model],
    selection: Option<&Selection>,
    current: &Value,
    files: &[codex::media::Media],
) -> Result<()> {
    let id = selection
        .map(|s| s.model.as_str())
        .or_else(|| current.as_str());
    let model = models
        .iter()
        .find(|m| Some(m.model.as_str()) == id)
        .ok_or("无法确认会话模型，请先选择支持附件的模型")?;
    for file in files {
        let (kind, reason) = match file {
            codex::media::Media::Image { .. } => {
                ("image", "模型未声明支持图片，请换模型或移除图片")
            }
            codex::media::Media::Audio { .. } => {
                ("audio", "模型未声明支持音频，请换模型或移除音频")
            }
        };
        if !model.input_modalities.iter().any(|m| m == kind) {
            return Err(reason);
        }
    }
    Ok(())
}

impl Selection {
    pub(super) fn validate(&self, engine: Engine, rows: &[Model]) -> Result<()> {
        let valid = match engine {
            Engine::Agy => self.effort.is_none() && agy_id(&self.model),
            Engine::Codex => rows.iter().any(|m| {
                m.model == self.model && self.effort.as_ref().is_none_or(|v| m.efforts.contains(v))
            }),
        };
        if valid {
            Ok(())
        } else {
            Err(INVALID)
        }
    }
}

impl Operation {
    // Only new submissions carry model parameters. Recovery uses the original identity.
    pub(super) fn with_model(&self, mut params: Value) -> Value {
        if let Some(s) = &self.selection {
            params["model"] = json!(s.model);
            if let Some(e) = &s.effort {
                params["effort"] = json!(e);
            }
        }
        params
    }
}

pub(super) fn available(engine: Engine, e: &Value) -> bool {
    let required: &[&str] = match engine {
        Engine::Codex => &["runtime.full", "model.select"],
        Engine::Agy => &[
            "thread.watch",
            "message.submit",
            "message.receipt",
            "desktop.models",
        ],
    };
    e["id"] == json!(engine)
        && e["status"] == "online"
        && e["protocol"] == "agent-v1"
        && e["capabilities"]
            .as_array()
            .is_some_and(|caps| required.iter().all(|key| caps.iter().any(|c| c == key)))
}

impl Client {
    pub(crate) async fn models(&self, engine: Engine) -> Result<Vec<Model>> {
        if self.device["role"] != "operator" {
            return Err(UNAVAILABLE);
        }
        let catalog = self.call("/gateway", "engines/list", json!({})).await?;
        if !catalog["engines"]
            .as_array()
            .is_some_and(|rows| rows.iter().any(|e| available(engine, e)))
        {
            return Err(UNAVAILABLE);
        }
        self.fetch_models(engine).await
    }

    pub(super) async fn fetch_models(&self, engine: Engine) -> Result<Vec<Model>> {
        let route = match engine {
            Engine::Codex => "/engines/codex",
            Engine::Agy => "/engines/agy",
        };
        timeout(Duration::from_secs(20), async {
            let mut ws = self.open(route).await?;
            let mut args = json!({"limit":100});
            if engine == Engine::Codex {
                args["includeHidden"] = json!(false);
            }
            let mut rows = Vec::<Model>::new();
            let mut cursors = std::collections::HashSet::new();
            for id in 2..12 {
                let page = rpc(&mut ws, id, "model/list", args.clone()).await?;
                for row in page["data"]
                    .as_array()
                    .filter(|a| a.len() <= 100)
                    .ok_or(BAD_LIST)?
                {
                    if let Some(m) = parse(engine, row) {
                        if !rows.iter().any(|prev| prev.model == m.model) {
                            rows.push(m);
                        }
                    }
                }
                match &page["nextCursor"] {
                    Value::Null => return Ok(rows),
                    Value::String(s)
                        if !s.is_empty() && s.len() <= 4096 && cursors.insert(s.clone()) =>
                    {
                        args["cursor"] = json!(s)
                    }
                    _ => return Err(BAD_LIST),
                }
            }
            Err(BAD_LIST)
        })
        .await
        .map_err(|_| TIMEOUT)?
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn media_needs_explicit_support_on_the_selected_model() {
        let models = [
            parse(
                Engine::Codex,
                &json!({"model":"pictures","inputModalities":["text","image"]}),
            )
            .unwrap(),
            parse(
                Engine::Codex,
                &json!({"model":"sound","inputModalities":["audio"]}),
            )
            .unwrap(),
        ];
        let sel = Selection {
            model: "sound".into(),
            effort: None,
        };
        let audio = [codex::media::Media::Audio { url: String::new() }];
        assert!(validate_media(&models, None, &json!("pictures"), &audio).is_err());
        assert!(validate_media(&models, None, &Value::Null, &audio).is_err());
        assert!(validate_media(&models, Some(&sel), &json!("pictures"), &audio).is_ok());
    }
    #[test]
    fn select_wire_slug_and_only_its_advertised_efforts() {
        let row = json!({"id":"entry","model":"slug","displayName":"Nice","supportedReasoningEfforts":[{"reasoningEffort":"max"}]});
        let rows = [parse(Engine::Codex, &row).unwrap()];
        let mut selection = Selection {
            model: "slug".into(),
            effort: Some("max".into()),
        };
        assert!(selection.validate(Engine::Codex, &rows).is_ok());
        assert!(selection.validate(Engine::Agy, &rows).is_err());
        selection.effort = Some("high".into());
        assert!(selection.validate(Engine::Codex, &rows).is_err());
        selection.effort = None;
        selection.model = "entry".into();
        assert!(selection.validate(Engine::Codex, &rows).is_err());
        assert!(parse(Engine::Codex, &json!({"model":"slug","hidden":true})).is_none());
    }
    #[test]
    fn default_omits_fields_and_pending_round_trips() {
        let mut op = Operation::new(Engine::Agy, "test".into(), "message".into()).unwrap();
        assert_eq!(op.with_model(json!({})), json!({}));
        assert!(serde_json::to_value(&op)
            .unwrap()
            .get("selection")
            .is_none());
        for invalid in ["", "-flag", "a b", "a/b", "模型", &"a".repeat(129)] {
            assert!(!agy_id(invalid));
        }
        op.selection = Some(Selection {
            model: "custom:v1.0-low".into(),
            effort: None,
        });
        let restored: Operation = serde_json::from_value(json!(op)).unwrap();
        assert_eq!(
            restored.with_model(json!({})),
            json!({"model":"custom:v1.0-low"})
        );
    }
}
