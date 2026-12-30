// Explicit opt-in only. Never print codes, tokens, thread IDs or message text.
use super::*;
use std::{path::PathBuf, process::Command};

struct Grant {
    cli: PathBuf,
    id: String,
}
impl Drop for Grant {
    fn drop(&mut self) {
        let status = Command::new(&self.cli).args(["revoke", &self.id]).output();
        if !matches!(status, Ok(s) if s.status.success()) {
            eprintln!("临时设备撤销失败，请使用 tapmyagent devices 核对");
            if !std::thread::panicking() {
                panic!("revoke failed")
            }
        }
    }
}

#[tokio::test]
#[ignore = "macOS only: uses a running gateway and temporarily authorizes an operator"]
async fn live_gateway() {
    let home = PathBuf::from(std::env::var_os("HOME").unwrap());
    let cli = home.join(".local/bin/tapmyagent");
    let dir = home.join("Library/Application Support/TapMyAgent");
    let pem = std::fs::read_to_string(dir.join("server/mac-public.pem")).unwrap();
    let pending = Command::new("sqlite3")
        .arg("-readonly")
        .arg(dir.join("devices.sqlite"))
        .arg(
            "select count(*) from pairing where expires>cast(strftime('%s','now') as integer)*1000",
        )
        .output()
        .unwrap();
    assert!(
        pending.status.success() && pending.stdout == b"0\n",
        "已有待配对的设备或无法核对，取消测试"
    );
    let output = Command::new(&cli).arg("pair").output().unwrap();
    assert!(output.status.success());
    let text = String::from_utf8(output.stdout).unwrap();
    let addr = text
        .split_whitespace()
        .find(|v| v.starts_with("wss://"))
        .unwrap();
    let code = text.lines().last().unwrap().trim().to_owned();
    let client = Client::pair(addr, code, &pem, |_| {}).await.unwrap();
    let device = client.info();
    let grant = Grant {
        cli,
        id: device["id"].as_str().unwrap().to_owned(),
    };
    let directory = client.browse(None, None).await.unwrap();
    assert_eq!(device["role"], "operator");
    for engine in ["agy", "codex"] {
        let entry = directory["engines"]
            .as_array()
            .unwrap()
            .iter()
            .find(|e| e["id"] == engine)
            .unwrap_or_else(|| panic!("{engine} missing from live catalog"));
        assert!(matches!(
            entry["status"].as_str(),
            Some("online" | "history")
        ));
        let result = client.browse(Some(engine.into()), None).await.unwrap();
        let rows = result["data"].as_array().unwrap();
        println!(
            "{engine}: {} threads, next={}",
            rows.len(),
            result["nextCursor"].is_string()
        );
        let ids = rows
            .iter()
            .filter_map(|t| t["id"].as_str())
            .collect::<std::collections::HashSet<_>>();
        assert!(!ids.is_empty(), "no readable threads");
        println!("{engine}: {} unique thread IDs", ids.len());
        if let Some(cursor) = result["nextCursor"].as_str() {
            let more = client
                .page(Some(engine.into()), None, Some(cursor.into()))
                .await
                .unwrap();
            let count = more["data"]
                .as_array()
                .unwrap()
                .iter()
                .filter_map(|t| t["id"].as_str())
                .filter(|id| !ids.contains(id))
                .collect::<std::collections::HashSet<_>>()
                .len();
            println!("next page has {count} new entries");
            assert!(count > 0);
        }
        let mut success = false;
        for row in rows.iter().take(3) {
            let id = row["id"].as_str().unwrap();
            let page = client
                .browse(Some(engine.into()), Some(id.into()))
                .await
                .unwrap();
            let turns = page["data"].as_array().unwrap();
            let items = turns.iter().filter_map(|t| t["items"].as_array()).flatten();
            let mut user = 0;
            let mut agent = 0;
            for i in items {
                if i["type"] == "userMessage"
                    && i["content"].as_array().is_some_and(|a| {
                        a.iter()
                            .any(|c| c["text"].as_str().is_some_and(|s| !s.is_empty()))
                    })
                {
                    user += 1;
                }
                if i["type"] == "agentMessage" && i["text"].as_str().is_some_and(|s| !s.is_empty())
                {
                    agent += 1;
                }
            }
            println!(
                "{engine}: {} turns, user={user}, agent={agent}, next={}",
                turns.len(),
                page["nextCursor"].is_string()
            );
            if user > 0 && agent > 0 {
                if let Some(cursor) = page["nextCursor"].as_str() {
                    let earlier = client
                        .page(Some(engine.into()), Some(id.into()), Some(cursor.into()))
                        .await
                        .unwrap();
                    let prior = earlier["data"].as_array().unwrap();
                    assert!(prior.iter().any(|t| t["id"].is_string()
                        && !turns.iter().any(|recent| recent["id"] == t["id"])));
                    println!("{engine}: {} older turns", prior.len());
                }
                success = true;
                break;
            }
        }
        assert!(success, "missing visible messages");
    }
    drop(grant);
    assert!(matches!(client.browse(None, None).await, Err(e) if e.contains("设备授权已失效")));
    println!("revocation verified");
}
