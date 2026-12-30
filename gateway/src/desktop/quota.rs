use super::*;
use chrono::{DateTime, Days, Local, TimeZone};
use std::{
    env,
    sync::{LazyLock, Mutex},
};

fn cli() -> Option<PathBuf> {
    let home = PathBuf::from(env::var_os("HOME")?);
    [
        home.join(".local/bin/agy"),
        "/opt/homebrew/bin/agy".into(),
        "/usr/local/bin/agy".into(),
    ]
    .into_iter()
    .find(|p| {
        p.metadata()
            .is_ok_and(|m| m.is_file() && m.mode() & 0o111 != 0)
    })
}
fn query() -> Result<Value> {
    let data = capture(
        Command::new(cli().context("未安装 AGY CLI")?)
            .args(["usage", "--json"])
            .current_dir(env::var_os("HOME").context("missing home")?),
        Duration::from_secs(18),
        512 * 1024,
    )?;
    Ok(serde_json::from_slice(&data)?)
}
fn limits(report: &Value) -> Result<Value> {
    let mut result = json!({});
    let command = &report["command"];
    if command["name"] == "usage" {
        for group in array(&command["data"]["groups"]).iter().take(16) {
            let name = string(&group["name"]);
            if name.trim().is_empty()
                || name.encode_utf16().count() > 96
                || name.bytes().any(|b| b < 32)
            {
                continue;
            }
            let name = name.trim();
            let mut item = json!({"limitName":name});
            for b in array(&group["buckets"]) {
                let Some(f) = b["remaining_fraction"]
                    .as_f64()
                    .filter(|f| (0.0..=1.0).contains(f))
                else {
                    continue;
                };
                let (key, mins) = match string(&b["window"]) {
                    "weekly" => ("primary", 10080),
                    "5h" => ("secondary", 300),
                    _ => continue,
                };
                let mut window =
                    json!({"usedPercent":((1.-f)*10000.).round()/100.,"windowDurationMins":mins});
                if let Ok(date) = DateTime::parse_from_rfc3339(string(&b["reset_time"]))
                    && date.timestamp() > 0
                {
                    window["resetsAt"] = json!(date.timestamp());
                }
                item[key] = window;
            }
            if item.get("primary").is_some() || item.get("secondary").is_some() {
                result[format!("agy:{name}")] = item;
            }
        }
    }
    ensure!(
        result.as_object().is_some_and(|m| !m.is_empty()),
        "AGY CLI 未提供模型额度百分比"
    );
    Ok(result)
}
static CACHE: LazyLock<Mutex<Option<(PathBuf, Value)>>> = LazyLock::new(|| Mutex::new(None));
impl Desktop {
    pub fn quota_available(&self) -> bool {
        cli().is_some()
    }
    pub(super) fn local_usage(&self, now: i64) -> Result<Value> {
        let start = Local
            .timestamp_opt(now, 0)
            .single()
            .context("无效日期")?
            .date_naive()
            .checked_sub_days(Days::new(29))
            .context("无效日期")?;
        let since = Local
            .from_local_datetime(&start.and_hms_opt(0, 0, 0).unwrap())
            .earliest()
            .context("无效日期")?
            .timestamp();
        let mut partial = false;
        let mut totals = BTreeMap::<String, u64>::new();
        let deadline = Instant::now() + Duration::from_secs(3);
        let catalog = self.catalog()?;
        for t in array(&catalog["threads"])
            .iter()
            .filter(|t| t["updatedAt"].as_i64().is_some_and(|v| v >= since))
        {
            if Instant::now() > deadline {
                partial = true;
                break;
            }
            let usage = read(&self.steps(string(&t["id"]))?, |db| {
                let mut counts = HashMap::<String, u64>::new();
                let mut stmt=db.prepare("SELECT metadata FROM steps WHERE step_type=15 AND length(metadata)<=131072 ORDER BY idx DESC LIMIT 10001")?;
                let mut rows = stmt.query([])?;
                let mut seen = 0;
                while let Some(row) = rows.next()? {
                    seen += 1;
                    if seen > 10000 || (seen % 100 == 0 && Instant::now() > deadline) {
                        partial = true;
                        break;
                    }
                    if let Some((at, tokens)) = wire::usage(row.get_ref(0)?.as_bytes()?)
                        && (since..=now).contains(&at)
                        && let Some(date) = Local.timestamp_opt(at, 0).single()
                    {
                        *counts.entry(date.date_naive().to_string()).or_default() += tokens;
                    }
                }
                Ok(counts)
            });
            if let Ok(counts) = usage {
                for (date, n) in counts {
                    *totals.entry(date).or_default() += n
                }
            } else {
                partial = true
            }
        }
        Ok(
            json!({"dailyUsageBuckets":totals.into_iter().map(|(start,tokens)|json!({"startDate":start,"tokens":tokens})).collect::<Vec<_>>(),"partial":partial}),
        )
    }
    pub fn quota(&self, force: bool) -> Result<Value> {
        let mut cache = CACHE
            .lock()
            .map_err(|_| anyhow::anyhow!("AGY 额度查询失败"))?;
        if let Some((base, value)) = cache.as_ref()
            && base == &self.base
            && Local::now().timestamp_millis()
                - value["updatedAt"].as_i64().unwrap_or_default() * 1000
                < if force { 5000 } else { 60000 }
        {
            return Ok(value.clone());
        }
        ensure!(self.quota_available(), "未安装 AGY CLI");
        let limits =
            limits(&query().map_err(|_| {
                anyhow::anyhow!("AGY 额度查询失败，请在 Mac 检查 agy usage --json")
            })?)?;
        let now = Local::now().timestamp();
        let mut result = json!({"rateLimitsByLimitId":limits,"updatedAt":now});
        if let Ok(history) = self.local_usage(now) {
            result["history"] = history;
        }
        *cache = Some((self.base.clone(), result.clone()));
        Ok(result)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn quotas_expose_only_verified_counters() {
        let report = json!({"response":"secret","command":{"name":"usage","data":{"groups":[{"name":"Model","description":"hidden","buckets":[{"window":"5h","remaining_fraction":0},{"window":"weekly","remaining_fraction":0.896823,"reset_time":"2026-12-29T11:24:45Z"}]}]}}});
        assert_eq!(
            limits(&report).unwrap(),
            json!({"agy:Model":{"limitName":"Model","primary":{"usedPercent":10.32,"windowDurationMins":10080,"resetsAt":1798543485_i64},"secondary":{"usedPercent":100.0,"windowDurationMins":300}}})
        );
        for f in [json!(null), json!(-1), json!(1.5), json!("0.9")] {
            assert!(limits(&json!({"command":{"name":"usage","data":{"groups":[{"name":"Model","buckets":[{"window":"5h","remaining_fraction":f}]}]}}})).is_err());
        }
    }
}
