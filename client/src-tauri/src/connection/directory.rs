// The gateway binds activity cursors to one connection and one snapshot.
// Pull only summary fields and leave message bodies on the gateway.
use super::*;
use std::collections::HashSet;

const INVALID: &str = "会话目录不完整，请刷新重试";

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Directory {
    pub engine: Engine,
    pub archived: bool,
    pub zone_id: String,
    pub day_starts: [i64; 4],
}

#[derive(Default)]
struct Snapshot {
    id: Option<String>,
    cursors: HashSet<String>,
    ids: HashSet<String>,
    rows: Vec<Value>,
    projects: Vec<Value>,
}

impl Snapshot {
    fn append(&mut self, mut page: Value, archived: bool) -> Result<Option<String>> {
        let id = page["snapshotId"]
            .as_str()
            .filter(|v| !v.is_empty())
            .ok_or(INVALID)?;
        if page["reset"] == true || self.id.as_deref().is_some_and(|old| old != id) {
            return Err(INVALID);
        }
        if self.id.is_none() {
            self.id = Some(id.to_owned());
            for p in page["projects"].as_array().ok_or(INVALID)? {
                self.projects.push(json!({"key":p["key"].as_str().ok_or(INVALID)?,
                    "name":p["name"].as_str().unwrap_or(""),"folders":p["folders"].as_array().ok_or(INVALID)?}));
            }
        }
        for row in page["data"].as_array_mut().ok_or(INVALID)? {
            let key = row["id"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or(INVALID)?;
            if !self.ids.insert(key.to_owned()) {
                continue;
            }
            row.as_object_mut().ok_or(INVALID)?.retain(|k, _| {
                matches!(
                    k.as_str(),
                    "id" | "name"
                        | "preview"
                        | "cwd"
                        | "forkedFromId"
                        | "projectId"
                        | "projectKey"
                        | "projectName"
                        | "canAcceptDirectInput"
                        | "updatedAt"
                        | "status"
                )
            });
            row["archived"] = json!(archived);
            self.rows.push(row.take());
        }
        if page["nextCursor"].is_null() {
            return Ok(None);
        }
        let next = page["nextCursor"]
            .as_str()
            .filter(|v| !v.is_empty())
            .ok_or(INVALID)?;
        if !self.cursors.insert(next.to_owned()) {
            return Err(INVALID);
        }
        Ok(Some(next.into()))
    }
}

impl Client {
    pub(crate) async fn directory(&self, request: Directory) -> Result<Value> {
        let route = match request.engine {
            Engine::Codex if self.device["role"] == "operator" => "/engines/codex",
            Engine::Codex => return Err(DENIED),
            Engine::Agy => "/engines/agy",
        };
        let read = async {
            let mut ws = self.open(route).await?;
            let mut snapshot = Snapshot::default();
            let base = json!({"archived":request.archived,"limit":100,
                "zoneId":request.zone_id,"dayStarts":request.day_starts});
            // A persistent peer retains its directory between calls. Request a
            // fresh snapshot on page one only, then pin its id for pagination.
            let mut params = base.clone();
            params["refresh"] = json!(true);
            let mut restarted = false;
            loop {
                let page = ws.request("activity/list", params.clone()).await?;
                if page["reset"] == true && !restarted {
                    restarted = true;
                    snapshot = Snapshot::default();
                    params = base.clone();
                    continue;
                }
                let Some(next) = snapshot.append(page, request.archived)? else {
                    return Ok(json!({"data":snapshot.rows,"projects":snapshot.projects}));
                };
                params["refresh"] = json!(false);
                params["cursor"] = json!(next);
                params["snapshotId"] = json!(snapshot.id);
            }
        };
        let result = timeout(Duration::from_secs(45), read)
            .await
            .map_err(|_| TIMEOUT)?;
        if matches!(result, Err(DENIED)) {
            self.call("/gateway", "engines/list", json!({})).await?;
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn pagination_rejects_stale_or_looping_snapshots_and_excludes_content() {
        let first = json!({"snapshotId":"a","projects":[{"key":"p:one","folders":["/test"]}],
            "data":[{"id":"one","turns":["secret"]}],"nextCursor":"more"});
        let mut s = Snapshot::default();
        assert_eq!(s.append(first.clone(), true).unwrap().unwrap(), "more");
        assert!(s.append(first, true).is_err());
        assert!(s.append(json!({"snapshotId":"b","data":[]}), true).is_err());
        assert!(s
            .append(json!({"snapshotId":"a","reset":true,"data":[]}), true)
            .is_err());
        assert_eq!(
            s.append(
                json!({"snapshotId":"a","data":[{"id":"one"},{"id":"two"}]}),
                true
            )
            .unwrap(),
            None
        );
        assert_eq!(s.rows.len(), 2);
        assert_eq!(s.rows[0], json!({"id":"one","archived":true}));
    }
}
