// Each engine connection owns its snapshots and search cursor. Only summary
// views may be read for text search, never tool output or hidden reasoning.
use anyhow::{Context, Result, ensure};
use serde_json::{Value as V, json};
use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
    time::{Duration, Instant},
};
use tokio::sync::{mpsc, oneshot};
use uuid::Uuid;

pub enum Event {
    Read(V, oneshot::Sender<V>),
    Reply(V),
}
type Tx = mpsc::Sender<Event>;
fn fresh() -> String {
    Uuid::new_v4().to_string()
}
fn strval(v: &V) -> &str {
    v.as_str().unwrap_or("")
}
fn time(t: &V) -> i64 {
    t["recencyAt"]
        .as_i64()
        .or_else(|| t["updatedAt"].as_i64())
        .unwrap_or_default()
}
fn title(t: &V) -> &str {
    let name = strval(&t["name"]).trim();
    if name.is_empty() {
        strval(&t["preview"])
    } else {
        name
    }
}
fn key(t: &V) -> &str {
    strval(&t["projectKey"])
}
fn matches(s: &V, q: &str) -> bool {
    strval(s).to_lowercase().contains(q)
}
fn projects_matching<'a>(projects: &'a [V], q: &str) -> HashSet<&'a str> {
    projects
        .iter()
        .filter(|x| {
            matches(&x["name"], q)
                || x["folders"]
                    .as_array()
                    .is_some_and(|a| a.iter().any(|s| matches(s, q)))
        })
        .map(|x| strval(&x["key"]))
        .collect()
}
async fn read(out: &Tx, method: &str, params: V) -> Result<V> {
    let (sender, recv) = oneshot::channel();
    out.send(Event::Read(
        json!({"method":method,"params":params}),
        sender,
    ))
    .await
    .map_err(|_| anyhow::anyhow!("引擎连接已断开"))?;
    let page = tokio::time::timeout(Duration::from_secs(15), recv).await??;
    ensure!(page["data"].is_array(), "引擎列表无效");
    Ok(page)
}
async fn all(out: &Tx, method: &str, mut params: V) -> Result<Vec<V>> {
    let mut rows = Vec::new();
    let mut ids = HashSet::new();
    let mut cursors = HashSet::new();
    params["limit"] = json!(100);
    loop {
        let mut page = read(out, method, params.clone()).await?;
        for mut row in page["data"].as_array_mut().unwrap().drain(..) {
            let id = strval(&row["id"]);
            ensure!(!id.is_empty(), "引擎列表缺少 ID");
            if !ids.insert(id.to_owned()) {
                continue;
            }
            if method == "thread/list" {
                row.as_object_mut().unwrap().remove("turns");
            }
            rows.push(row);
        }
        if page["nextCursor"].is_null() {
            break;
        }
        let next = strval(&page["nextCursor"]);
        ensure!(
            !next.is_empty() && cursors.insert(next.to_owned()),
            "引擎分页游标无效"
        );
        params["cursor"] = json!(next);
    }
    Ok(rows)
}
struct Snapshot {
    id: String,
    threads: Arc<Vec<V>>,
    projects: Vec<V>,
}
fn group(id: &str, path: &str, folders: Vec<String>, name: &str) -> V {
    let k = if id.is_empty() {
        format!("d:{path}")
    } else {
        format!("p:{id}")
    };
    let label = if name.trim().is_empty() {
        path.rsplit(['/', '\\'])
            .find(|x| !x.is_empty())
            .unwrap_or(if path.is_empty() { "未分组" } else { path })
    } else {
        name.trim()
    };
    json!({"key":k,"name":label,"path":path,"folders":folders,"projectId":(!id.is_empty()).then_some(id),"count":0,"lastActiveAt":0})
}
impl Snapshot {
    async fn load(tx: &Tx, native: bool, archived: bool) -> Result<Self> {
        let projects = async {
            if native {
                all(
                    tx,
                    "project/list",
                    json!({"sortKey":"recencyAt","sortDirection":"desc"}),
                )
                .await
            } else {
                Ok(vec![])
            }
        };
        let (projects, mut threads) = tokio::try_join!(
            projects,
            all(
                tx,
                "thread/list",
                json!({"archived":archived,"sortKey":"recency_at","sortDirection":"desc"})
            )
        )?;
        let mut groups = HashMap::new();
        let mut roots = HashMap::new();
        for p in projects {
            let mut folders = Vec::new();
            for root in p["roots"].as_array().context("项目目录无效")? {
                let path = strval(&root["path"]).to_owned();
                if !path.is_empty() && !folders.contains(&path) {
                    folders.push(path)
                }
            }
            let g = group(
                strval(&p["id"]),
                folders.first().map(String::as_str).unwrap_or(""),
                folders.clone(),
                strval(&p["name"]),
            );
            let k = strval(&g["key"]).to_owned();
            for f in folders {
                roots
                    .entry(f)
                    .and_modify(|key| *key = None)
                    .or_insert(Some(k.clone()));
            }
            groups.insert(k, g);
        }
        for t in &mut threads {
            let cwd = t["cwd"].as_str().context("会话摘要无效")?;
            ensure!(
                t["recencyAt"]
                    .as_i64()
                    .or_else(|| t["updatedAt"].as_i64())
                    .is_some(),
                "会话摘要无效"
            );
            let id = strval(&t["projectId"]);
            let k = if !id.is_empty() {
                format!("p:{id}")
            } else {
                roots
                    .get(cwd)
                    .cloned()
                    .flatten()
                    .unwrap_or_else(|| format!("d:{cwd}"))
            };
            let g = groups.entry(k).or_insert_with(|| {
                group(
                    id,
                    cwd,
                    if cwd.is_empty() && id.is_empty() {
                        vec![]
                    } else {
                        vec![cwd.to_owned()]
                    },
                    "",
                )
            });
            t["projectKey"] = g["key"].clone();
            t["projectName"] = g["name"].clone();
        }
        threads.sort_by(|a, b| {
            time(b).cmp(&time(a)).then_with(|| {
                strval(&a["id"])
                    .encode_utf16()
                    .cmp(strval(&b["id"]).encode_utf16())
            })
        });
        let mut projects: Vec<_> = groups.into_values().collect();
        projects.sort_by(|a, b| strval(&a["key"]).cmp(strval(&b["key"])));
        Ok(Self {
            id: fresh(),
            threads: Arc::new(threads),
            projects,
        })
    }
    fn list(&self, p: &V) -> Result<V> {
        const KEYS: [&str; 5] = ["t:today", "t:yesterday", "t:week", "t:month", "t:older"];
        let limit = p
            .get("limit")
            .map_or(Some(50), V::as_u64)
            .context("分页参数错误")? as usize;
        let group = p["groupKey"].as_str();
        let mut drafts = vec![];
        if let Some(a) = p.get("draftIds") {
            for id in a.as_array().context("分页参数错误")? {
                let id = id.as_str().context("分页参数错误")?;
                if !drafts.contains(&id) {
                    drafts.push(id)
                }
            }
        }
        ensure!(
            (1..=100).contains(&limit)
                && (p["groupKey"].is_null() || group.is_some())
                && p.get("searchTerm").is_none_or(V::is_string),
            "分页参数错误"
        );
        let zone = strval(&p["zoneId"]);
        let starts: Vec<_> = p["dayStarts"]
            .as_array()
            .context("本地日期范围无效")?
            .iter()
            .filter_map(V::as_i64)
            .collect();
        ensure!(
            !zone.is_empty()
                && zone.encode_utf16().count() <= 128
                && starts.len() == 4
                && p["dayStarts"].as_array().unwrap().len() == 4
                && starts.windows(2).all(|a| a[0] >= a[1])
                && starts.iter().all(|n| n.unsigned_abs() < 1 << 53),
            "本地日期范围无效"
        );
        let bucket = |at: i64| KEYS[starts.iter().position(|&n| at > 0 && at >= n).unwrap_or(4)];
        let day = |t: &V| bucket(time(t));
        let query = strval(&p["searchTerm"]).trim().to_lowercase();
        let archived = p["archived"] == true;
        let scope = json!([archived, group, query, zone, starts]).to_string();
        let reset = || json!({"snapshotId":self.id,"reset":true,"data":[],"nextCursor":null});
        if !p["snapshotId"].is_null() && p["snapshotId"] != self.id {
            return Ok(reset());
        }
        if let Some(g) = group {
            ensure!(
                KEYS.contains(&g) || self.projects.iter().any(|v| v["key"] == g),
                "分组不存在，请刷新"
            )
        }
        let hits = projects_matching(&self.projects, &query);
        let rows: Vec<_> = self
            .threads
            .iter()
            .filter(|t| {
                group.is_none_or(|g| g == key(t) || g == day(t))
                    && (query.is_empty()
                        || hits.contains(key(t))
                        || title(t).to_lowercase().contains(&query))
            })
            .collect();
        let mut start = 0;
        if !p["cursor"].is_null() {
            let c: V = serde_json::from_str(strval(&p["cursor"])).context("会话游标无效")?;
            ensure!(
                c[0] == scope && c[2].is_i64() && c[3].is_string(),
                "会话游标无效"
            );
            if c[1] != self.id {
                return Ok(reset());
            }
            let at = c[2].as_i64().unwrap();
            start = rows.partition_point(|t| {
                time(t) > at
                    || (time(t) == at
                        && strval(&t["id"])
                            .encode_utf16()
                            .cmp(strval(&c[3]).encode_utf16())
                            .is_le())
            });
        }
        let annotate = |t: &V| {
            let mut row = t.clone();
            row["timeKey"] = json!(day(t));
            row
        };
        let data: Vec<_> = rows
            .iter()
            .skip(start)
            .take(limit)
            .map(|t| annotate(t))
            .collect();
        let cursor = (start + data.len() < rows.len()).then(|| {
            let t = data.last().unwrap();
            json!([scope, self.id, time(t), t["id"]]).to_string()
        });
        let mut reply = json!({"snapshotId":self.id,"data":data,"nextCursor":cursor});
        if group.is_some() || !p["cursor"].is_null() {
            return Ok(reply);
        }
        let mut counts = HashMap::new();
        let mut seen = HashSet::new();
        for &t in &rows {
            if !drafts.is_empty() {
                seen.insert(strval(&t["id"]));
            }
            let at = time(t);
            for k in [bucket(at), key(t)] {
                counts.entry(k).or_insert((0, at)).0 += 1
            }
        }
        reply["focus"] = rows
            .iter()
            .find(|t| t["id"] == p["focusId"])
            .map(|t| annotate(t))
            .unwrap_or(V::Null);
        drafts.retain(|id| !archived && query.is_empty() && !seen.contains(id));
        reply["missingDraftIds"] = json!(drafts);
        reply["times"] = V::Array(
            KEYS.iter()
                .filter_map(|k| counts.get(k).map(|c| json!({"key":k,"count":c.0})))
                .collect(),
        );
        let mut projects: Vec<_> = self
            .projects
            .iter()
            .filter_map(|g| {
                let k = strval(&g["key"]);
                let (count, at) = counts.get(k).copied().unwrap_or_default();
                if count == 0 && (archived || !hits.contains(k)) {
                    return None;
                }
                let mut group = g.clone();
                group["count"] = json!(count);
                group["lastActiveAt"] = json!(at);
                Some(group)
            })
            .collect();
        projects.sort_by_key(|g| std::cmp::Reverse(g["lastActiveAt"].as_i64()));
        reply["projects"] = V::Array(projects);
        Ok(reply)
    }
}

struct Scan {
    token: String,
    query: String,
    threads: Arc<Vec<V>>,
    rows: Vec<usize>,
    text: bool,
    offset: usize,
    skipped: usize,
    cursor: Option<String>,
    seen: HashSet<String>,
    expires: Instant,
}
fn snippet(body: &str, q: &str) -> Option<String> {
    let lower = body.to_lowercase();
    let at = lower.find(q)?;
    let start = lower[..at].encode_utf16().count();
    let units = body
        .encode_utf16()
        .take(start + q.encode_utf16().count() + 65)
        .skip(start.saturating_sub(42))
        .collect::<Vec<_>>();
    Some(String::from_utf16_lossy(&units))
}
fn find(page: &V, query: &str) -> Option<V> {
    for turn in page["data"].as_array()? {
        for item in turn["items"].as_array().into_iter().flatten() {
            let text = match strval(&item["type"]) {
                "agentMessage" if item["phase"] != "commentary" => strval(&item["text"]).to_owned(),
                "userMessage" => item["content"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter(|v| v["type"] == "text")
                    .map(|v| strval(&v["text"]))
                    .collect::<Vec<_>>()
                    .join("\n"),
                _ => continue,
            };
            if let Some(s) = snippet(&text, query) {
                return Some(json!({"turnId":turn["id"],"itemId":item["id"],"snippet":s}));
            }
        }
    }
    None
}
impl Scan {
    fn new(p: &V, snapshot: &Snapshot) -> Result<Self> {
        let query = strval(&p["query"]).trim().to_lowercase();
        let text = p["text"] == true;
        ensure!(
            query.encode_utf16().count() <= 256 && (!text || !query.is_empty()),
            "搜索条件无效"
        );
        let ids = if p["ids"].is_null() {
            None
        } else {
            Some(
                p["ids"]
                    .as_array()
                    .context("搜索条件无效")?
                    .iter()
                    .map(|s| s.as_str().context("搜索条件无效"))
                    .collect::<Result<HashSet<_>>>()?,
            )
        };
        let hits = projects_matching(&snapshot.projects, &query);
        let rows = snapshot
            .threads
            .iter()
            .enumerate()
            .filter(|(_, t)| {
                ids.as_ref().is_none_or(|a| a.contains(strval(&t["id"])))
                    && (strval(&p["project"]).is_empty() || p["project"] == t["projectKey"])
                    && (p["running"] != true || t["status"]["type"] == "active")
                    && (text
                        || query.is_empty()
                        || hits.contains(key(t))
                        || matches(&t["name"], &query)
                        || matches(&t["preview"], &query))
            })
            .map(|(index, _)| index)
            .collect();
        Ok(Self {
            threads: snapshot.threads.clone(),
            token: fresh(),
            query,
            rows,
            text,
            offset: 0,
            skipped: 0,
            cursor: None,
            seen: HashSet::new(),
            expires: Instant::now(),
        })
    }
    async fn batch(&mut self, out: &Tx) -> Result<V> {
        let mut data = vec![];
        let until = Instant::now() + Duration::from_secs(30);
        for _ in 0..if self.text { 8 } else { 40 } {
            let Some(t) = self
                .rows
                .get(self.offset)
                .map(|&index| &self.threads[index])
            else {
                break;
            };
            if Instant::now() >= until {
                break;
            }
            let mut label = strval(&t["name"]).to_owned();
            if label.is_empty() {
                label = strval(&t["preview"]).chars().take(120).collect()
            }
            if label.is_empty() {
                label = "未命名会话".into()
            }
            let mut hit = json!({"id":t["id"],"title":label,"project":t["projectName"]});
            if self.text {
                let mut params = json!({"threadId":t["id"],"itemsView":"summary","sortDirection":"desc","limit":20});
                if let Some(c) = &self.cursor {
                    params["cursor"] = json!(c)
                }
                match read(out, "thread/turns/list", params).await {
                    Ok(page) => {
                        if let Some(V::Object(fields)) = find(&page, &self.query) {
                            hit.as_object_mut().unwrap().extend(fields);
                            data.push(hit);
                        } else if !page["nextCursor"].is_null() {
                            let next = strval(&page["nextCursor"]);
                            if !next.is_empty() && self.seen.insert(next.to_owned()) {
                                self.cursor = Some(next.to_owned());
                                continue;
                            }
                            self.skipped += 1;
                        }
                    }
                    Err(_) => self.skipped += 1,
                }
            } else {
                data.push(hit)
            }
            self.offset += 1;
            self.cursor = None;
            self.seen.clear();
        }
        self.expires = Instant::now() + Duration::from_secs(300);
        self.token = fresh();
        Ok(
            json!({"data":data,"checked":self.offset,"total":self.rows.len(),"skipped":self.skipped,"nextCursor":(self.offset<self.rows.len()).then_some(&self.token)}),
        )
    }
}
#[derive(Default)]
struct Index {
    slots: [Option<Snapshot>; 2],
    scan: Option<Scan>,
}
impl Index {
    async fn request(&mut self, tx: &Tx, native: bool, q: &V) -> Result<V> {
        let p = &q["params"];
        let search = q["method"] == "activity/search";
        if search && !p["cursor"].is_null() {
            let scan = self.scan.as_mut().context("搜索已过期，请重试")?;
            ensure!(
                scan.expires > Instant::now() && p["cursor"] == scan.token,
                "搜索已过期，请重试"
            );
            return scan.batch(tx).await;
        }
        let archived = p["archived"] == true;
        let slot = &mut self.slots[archived as usize];
        if slot.is_none() || (!search && p["refresh"] == true) {
            let snapshot = Snapshot::load(tx, native, archived).await?;
            if !slot.as_ref().is_some_and(|s| {
                p["knownSnapshot"] == s.id
                    && s.threads == snapshot.threads
                    && s.projects == snapshot.projects
            }) {
                *slot = Some(snapshot)
            }
        }
        let snap = slot.as_ref().unwrap();
        if !search {
            return snap.list(p);
        }
        self.scan = Some(Scan::new(p, snap)?);
        self.scan.as_mut().unwrap().batch(tx).await
    }
}
// Only registered for the operator-only Codex route. Resolve the root from
// the engine for every read, never from an absolute path supplied by a client.
async fn project_file(tx: &Tx, p: &V) -> Result<V> {
    let thread = strval(&p["threadId"]);
    let path = strval(&p["path"]);
    ensure!(!thread.is_empty() && thread.len() <= 128 && !path.is_empty() && path.len() <= 4096);
    let page = read(
        tx,
        "thread/list",
        json!({"archived":false,"includedThreadIds":[thread],"limit":1}),
    )
    .await?;
    let t = page["data"]
        .as_array()
        .unwrap()
        .iter()
        .find(|r| r["id"] == thread && r["archived"] != true)
        .context("会话不可用")?;
    let root = std::path::PathBuf::from(strval(&t["cwd"]));
    let file = root.join(path);
    let download = p.get("download").cloned();
    tokio::task::spawn_blocking(move || {
        if let Some(request) = download {
            return crate::desktop::file_chunk(&root, &file, &request);
        }
        let meta = crate::desktop::open_file(&root, &file, false)?;
        ensure!(
            meta["sizeBytes"]
                .as_u64()
                .is_some_and(|v| v <= 8 * 1024 * 1024)
        );
        let body = crate::desktop::open_file(&root, &file, true)?;
        ensure!(strval(&body["dataBase64"]).len() <= 11_184_812);
        Ok(body)
    })
    .await?
}

pub async fn serve(native: bool, codex: bool, mut inbox: mpsc::Receiver<V>, out: Tx) {
    let mut index = Index::default();
    while let Some(first) = inbox.recv().await {
        // Invalidations received while a scan was running share the next scan.
        // Drain before awaiting so later mutations still trigger a fresh pass.
        let mut batch = vec![first];
        while batch.len() < 32 {
            let Ok(next) = inbox.try_recv() else { break };
            batch.push(next);
        }
        let mut refreshed = [false; 2];
        for mut q in batch {
            let slot = usize::from(q["params"]["archived"] == true);
            let refresh = q["method"] == "activity/list" && q["params"]["refresh"] == true;
            if refresh && refreshed[slot] {
                q["params"]["refresh"] = json!(false);
            }
            let file = codex && q["method"] == "activity/file";
            let result = if file {
                project_file(&out, &q["params"]).await
            } else {
                index.request(&out, native, &q).await
            };
            if refresh && result.is_ok() {
                refreshed[slot] = true
            }
            let reply = match result {
                Ok(result) => json!({"id":q["id"],"result":result}),
                Err(e) => {
                    let message = if file {
                        "文件不可读取，请检查项目范围、文件类型及大小".into()
                    } else if codex {
                        "无法读取会话目录，请刷新重试".into()
                    } else {
                        e.to_string()
                    };
                    json!({"id":q["id"],"error":{"code":-32010,"message":message}})
                }
            };
            if out.send(Event::Reply(reply)).await.is_err() {
                return;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_public_text() {
        let page = json!({"data":[{"id":"t","items":[{"type":"agentMessage","phase":"commentary","text":"secret"},{"type":"tool","text":"secret"},{"id":"u","type":"userMessage","content":[{"type":"text","text":"中文 HELLO"}]}]}]});
        assert!(find(&page, "secret").is_none());
        assert_eq!(find(&page, "hello").unwrap()["itemId"], "u");
    }
    #[test]
    fn paging() {
        let snap = Snapshot {
            id: "snap".into(),
            projects: vec![group("x", "/x", vec![], "X")],
            threads: Arc::new(vec![
                json!({"id":"1","projectKey":"p:x","updatedAt":30}),
                json!({"id":"2","projectKey":"p:x","updatedAt":20}),
            ]),
        };
        let mut p = json!({"zoneId":"UTC","dayStarts":[30,20,10,0],"draftIds":["2","3"],"limit":1});
        let a = snap.list(&p).unwrap();
        assert_eq!(a["missingDraftIds"], json!(["3"]));
        assert_eq!(a["projects"][0]["count"], 2);
        p["cursor"] = a["nextCursor"].clone();
        assert_eq!(snap.list(&p).unwrap()["data"][0]["timeKey"], "t:yesterday");
        p["archived"] = json!(true);
        assert!(snap.list(&p).is_err());
    }

    #[tokio::test]
    async fn refresh_coalesces_after_blocked_read() {
        let (tx, rx) = mpsc::channel(8);
        let (out, mut events) = mpsc::channel(8);
        let worker = tokio::spawn(serve(false, true, rx, out));
        let request = |id| json!({"method":"activity/list","id":id,"params":{"refresh":true,"zoneId":"UTC","dayStarts":[3,2,1,0]}});
        tx.send(request(1)).await.unwrap();
        let Some(Event::Read(_, first)) = events.recv().await else {
            panic!()
        };
        tx.send(request(2)).await.unwrap();
        tx.send(request(3)).await.unwrap();
        drop(tx);
        first.send(V::Null).unwrap();
        let Some(Event::Reply(failed)) = events.recv().await else {
            panic!()
        };
        assert_eq!(failed["error"]["code"], -32010);
        let Some(Event::Read(_, next)) = events.recv().await else {
            panic!()
        };
        next.send(json!({"data":[]})).unwrap();
        let Some(Event::Reply(second)) = events.recv().await else {
            panic!()
        };
        let Some(Event::Reply(third)) = events.recv().await else {
            panic!()
        };
        assert_eq!(second["id"], 2);
        assert_eq!(third["id"], 3);
        assert!(second["result"]["snapshotId"].is_string());
        assert_eq!(second["result"], third["result"]);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn scoped_search_pages_and_excludes_ambiguous_roots() -> Result<()> {
        let (out, mut events) = mpsc::channel(8);
        let fixture = tokio::spawn(async move {
            let mut pages = 0;
            while let Some(Event::Read(q, reply)) = events.recv().await {
                let page = match strval(&q["method"]) {
                    "project/list" => {
                        json!({"data":[{"id":"one","roots":[{"path":"/same"}]},{"id":"two","roots":[{"path":"/same"}]}]})
                    }
                    "thread/list" => {
                        json!({"data":[{"id":"a","projectId":"one","cwd":"/same","updatedAt":1},{"id":"b","cwd":"/same","updatedAt":2,"turns":["private"]}]})
                    }
                    "thread/turns/list" => {
                        pages += 1;
                        assert_eq!(q["params"]["itemsView"], "summary");
                        assert_eq!(q["params"]["threadId"], "b");
                        if pages <= 8 {
                            json!({"data":[],"nextCursor":pages.to_string()})
                        } else {
                            json!({"data":[{"id":"t","items":[{"type":"agentMessage","text":"Needle","id":"i"}]}]})
                        }
                    }
                    _ => panic!(),
                };
                reply.send(page).unwrap();
            }
        });
        let mut index = Index::default();
        let a=index.request(&out,true,&json!({"method":"activity/search","params":{"text":true,"project":"d:/same","query":"needle"}})).await?;
        assert_eq!(a["checked"], 0);
        assert_eq!(a["total"], 1);
        let more = json!({"method":"activity/search","params":{"cursor":a["nextCursor"]}});
        let b = index.request(&out, true, &more).await?;
        assert_eq!(b["data"][0]["itemId"], "i");
        assert!(index.request(&out, true, &more).await.is_err());
        drop(out);
        fixture.await?;
        Ok(())
    }
}

#[cfg(test)]
mod file_tests {
    use super::*;
    use std::{fs, os::unix::fs::symlink};
    #[tokio::test]
    async fn file_lookup_uses_the_actual_thread_and_rejects_links_and_parent_paths() -> Result<()> {
        let tmp = std::env::temp_dir().canonicalize()?.join(fresh());
        let root = tmp.join("project");
        fs::create_dir_all(&root)?;
        fs::write(root.join("ok.txt"), "ok")?;
        fs::write(tmp.join("outside.txt"), "outside")?;
        fs::write(root.join(".private"), "private")?;
        symlink(tmp.join("outside.txt"), root.join("alias"))?;
        fs::hard_link(tmp.join("outside.txt"), root.join("hard"))?;
        let (tx, mut rx) = mpsc::channel(2);
        let dir = root.clone();
        let server = tokio::spawn(async move {
            while let Some(Event::Read(req, sender)) = rx.recv().await {
                assert_eq!(req["method"], "thread/list");
                assert_eq!(req["params"]["archived"], false);
                let _ = sender.send(json!({"data":[{"id":"real","cwd":dir}]}));
            }
        });
        for (id, path, ok) in [
            ("real", "ok.txt", true),
            ("other", "ok.txt", false),
            ("real", "../outside.txt", false),
            ("real", "alias", false),
            ("real", "hard", false),
            ("real", ".private", false),
        ] {
            let v = project_file(&tx, &json!({"threadId":id,"path":path,"cwd":tmp})).await;
            assert_eq!(v.is_ok(), ok);
            let part = project_file(
                &tx,
                &json!({"threadId":id,"path":path,"download":{"offset":0}}),
            )
            .await;
            assert_eq!(part.is_ok(), ok);
            if ok {
                assert_eq!(part?["dataBase64"], "b2s=");
                assert_eq!(v?["dataBase64"], "b2s=")
            }
        }
        let large = root.join("large.apk");
        let f = fs::File::create(&large)?;
        f.set_len(32 * 1024 * 1024)?;
        let mut q = json!({"threadId":"real","path":"large.apk"});
        assert!(project_file(&tx, &q).await.is_err());
        q["download"] = json!({"offset":0});
        let start = project_file(&tx, &q).await?;
        assert_eq!(start["sizeBytes"], 32 * 1024 * 1024);
        assert_eq!(start["dataBase64"].as_str().unwrap().len(), 1_398_104);
        q["download"] = json!({"offset":32*1024*1024-1,"revision":start["revision"]});
        assert_eq!(project_file(&tx, &q).await?["dataBase64"], "AA==");
        f.set_len(1)?;
        q["download"]["offset"] = json!(1);
        assert!(project_file(&tx, &q).await.is_err());
        f.set_len(32 * 1024 * 1024 + 1)?;
        q["download"] = json!({"offset":0});
        assert!(project_file(&tx, &q).await.is_err());
        f.set_len(0)?;
        assert_eq!(project_file(&tx, &q).await?["dataBase64"], "");
        drop(tx);
        server.await?;
        fs::remove_dir_all(tmp)?;
        Ok(())
    }
}
