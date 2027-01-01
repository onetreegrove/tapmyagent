use super::*;
use std::os::unix::fs::symlink;

struct Fixture(Desktop);
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0.base);
    }
}
impl Fixture {
    fn new() -> Result<Self> {
        let base = PathBuf::from("/tmp").join(format!("desktop-fixture-{}", uuid::Uuid::new_v4()));
        fs::create_dir(&base)?;
        let fixture = Self(Desktop {
            base: base.clone(),
            state: base.clone(),
            plist: base.join("app.plist"),
            version: "2.43.1".into(),
            simulated: true,
        });
        let d = &fixture.0;
        fs::create_dir_all(base.join("config/projects"))?;
        fs::create_dir_all(base.join("antigravity/conversations"))?;
        fs::write(base.join("config/projects/one.json"),json!({"id":"project","name":"a/b","projectResources":{"resources":[{"folderUri":Url::from_file_path(&base).unwrap().to_string()}]}}).to_string())?;
        let db = Connection::open(d.index())?;
        db.execute_batch("CREATE TABLE conversation_summaries(conversation_id,project_id,title,last_modified_time,not_fully_idle,status,step_count,source,app_data_dir,nesting_depth);
        CREATE TABLE conversations_fts(conversation_id,chunk_index,user_body,agent_body,user_step_byte_offsets,agent_step_byte_offsets,archived,chunk_first_step,chunk_last_step);
        INSERT INTO conversation_summaries VALUES('one','project','one','2026-12-26',0,'CASCADE_RUN_STATUS_IDLE',2,'','antigravity',0);
        INSERT INTO conversation_summaries VALUES('cli','project','cli','2026-12-26',0,'CASCADE_RUN_STATUS_IDLE',2,'CLI','antigravity',0);
        INSERT INTO conversations_fts VALUES('one',0,'你好','answer',cast('[[0,0]]' as blob),cast('[[1,0]]' as blob),0,0,1)")?;
        Connection::open(d.steps("one")?)?.execute_batch("CREATE TABLE steps(idx,step_type,status,step_payload,metadata,error_details); INSERT INTO steps(idx,step_type,status) VALUES(0,14,3),(1,15,3);CREATE TABLE gen_metadata(idx,data);")?;
        Ok(fixture)
    }
}
#[test]
fn desktop_catalog_published_head_and_offsets() -> Result<()> {
    let f = Fixture::new()?;
    let d = &f.0;
    let catalog = d.catalog()?;
    assert_eq!(array(&catalog["threads"]).len(), 1);
    let t = &catalog["threads"][0];
    assert_eq!(t["cwd"], "agy://project/a／b");
    assert_eq!(d.history(t)?[0]["items"][0]["content"][0]["text"], "你好");
    let head = d.head("one")?;
    assert_eq!(
        head["revision"],
        hash(json!(["one", "project", 2, "2026-12-26", "answer"]))
    );
    assert_eq!(d.appended("one", "project", 0)?.as_deref(), Some("你好"));
    assert!(d.appended("one", "other", 0)?.is_none());
    assert!(d.head("cli")?.is_null());
    assert!(d.head("../one")?.is_null());
    let db = Connection::open(d.index())?;
    db.execute_batch("UPDATE conversations_fts SET agent_body=''")?;
    assert!(d.head("one")?.is_null());
    db.execute_batch("UPDATE conversations_fts SET agent_body='answer',archived=1")?;
    assert!(d.head("one")?.is_null());
    Ok(())
}
#[test]
fn stop_bound_to_active_turn() -> Result<()> {
    let f = Fixture::new()?;
    let d = &f.0;
    let db = Connection::open(d.index())?;
    db.execute_batch("UPDATE conversation_summaries SET status='CASCADE_RUN_STATUS_RUNNING',step_count=3;UPDATE conversations_fts SET agent_body=''")?;
    Connection::open(d.steps("one")?)?
        .execute_batch("INSERT INTO steps(idx,step_type,status) VALUES(2,132,3)")?;
    let turn = d.active_turn("one")?.unwrap();
    d.record_stop("one", &turn)?;
    db.execute_batch("UPDATE conversation_summaries SET status='CASCADE_RUN_STATUS_IDLE'")?;
    assert_eq!(d.head("one")?["stopped"], json!({"index":0,"text":"你好"}));
    db.execute_batch("UPDATE conversation_summaries SET step_count=4")?;
    assert!(d.head("one")?.is_null());
    Ok(())
}
#[test]
fn files_and_resources_redact_secrets() -> Result<()> {
    let f = Fixture::new()?;
    let d = &f.0;
    let catalog = d.catalog()?;
    fs::write(d.base.join("one.txt"), "test")?;
    fs::write(d.base.join(".env"), "secret")?;
    fs::write(d.base.join("private.key"), "secret")?;
    symlink(d.base.join("one.txt"), d.base.join("link"))?;
    let get = |file: &str| {
        d.extra(
            "fs/readFile",
            &json!({"threadId":"one","path":format!("/__agy_project__/{file}")}),
            &catalog,
            true,
        )
    };
    assert_eq!(get("one.txt")?["dataBase64"], "dGVzdA==");
    let download = |file: &str, offset: u64, rev: Value| {
        d.extra(
            "fs/readFile",
            &json!({"threadId":"one","path":format!("/__agy_project__/{file}"),
            "download":{"offset":offset,"revision":rev}}),
            &catalog,
            true,
        )
    };
    let part = download("one.txt", 0, Value::Null)?;
    assert_eq!(part["dataBase64"], "dGVzdA==");
    assert_eq!(
        download("one.txt", 2, part["revision"].clone())?["dataBase64"],
        "c3Q="
    );
    fs::write(d.base.join("one.txt"), "changed")?;
    assert!(download("one.txt", 2, part["revision"].clone()).is_err());
    for file in ["../outside", "link", "private.key", ".env"] {
        assert!(download(file, 0, Value::Null).is_err());
        assert!(get(file).is_err())
    }
    fs::hard_link(d.base.join("one.txt"), d.base.join("other"))?;
    assert!(get("one.txt").is_err());
    fs::create_dir_all(d.base.join("config/skills/example"))?;
    fs::write(
        d.base.join("config/skills/example/SKILL.md"),
        "---\nname: example\ndescription: Demo\n---\nsecret",
    )?;
    fs::write(
        d.base.join("config/mcp_config.json"),
        r#"{"mcpServers":{"demo":{"env":{"KEY":"secret"}}}}"#,
    )?;
    let data = d.extra(
        "desktop/inspect",
        &json!({"section":"resources","threadId":"one"}),
        &catalog,
        true,
    )?;
    assert!(!data.to_string().contains("secret"));
    assert_eq!(data["data"][0]["title"], "example");
    assert_eq!(data["data"][1]["title"], "demo");
    Ok(())
}
#[test]
fn wire_unknown_or_unmatched_fields_are_not_visible() {
    assert_eq!(
        wire::visible(&[162, 1, 6, 10, 1, 65, 66, 1, 65]).unwrap(),
        "A"
    );
    assert!(wire::visible(&[162, 1, 6, 10, 1, 65, 66, 1, 66]).is_err());
    assert!(wire::visible(&[255]).is_err());
    assert_eq!(
        wire::usage(&[10, 2, 8, 3, 74, 10, 16, 40, 24, 7, 40, 2, 72, 3, 80, 4]),
        Some((3, 49))
    );
    assert_eq!(
        wire::usage(&[10, 2, 8, 3, 74, 10, 16, 40, 24, 8, 40, 2, 72, 3, 80, 4]),
        None
    );
    assert!(split("苹果", b"[[0,1]]", true).is_err());
}

#[test]
fn reports_generation_only_in_range_and_omits_private_details() -> Result<()> {
    let f = Fixture::new()?;
    let d = &f.0;
    let now = chrono::DateTime::parse_from_rfc3339("2026-12-29T12:00:00Z")?.timestamp();
    let db = Connection::open(d.steps("one")?)?;
    for (idx, kind, days) in [
        (2, 15, 4),
        (3, 15, 4),
        (4, 15, 31),
        (5, 132, 4),
        (6, 15, -1),
    ] {
        let mut seconds = now - days * 86400;
        let mut metadata = vec![10, 6, 8];
        while seconds >= 128 {
            metadata.push((seconds % 128) as u8 | 128);
            seconds /= 128;
        }
        metadata.push(seconds as u8);
        metadata.extend_from_slice(&[74, 10, 16, 40, 24, 7, 40, 2, 72, 3, 80, 4]);
        db.execute(
            "INSERT INTO steps(idx,step_type,status,metadata) VALUES(?,?,3,?)",
            params![idx, kind, metadata],
        )?;
    }
    let history = d.local_usage(now)?;
    assert_eq!(array(&history["dailyUsageBuckets"]).len(), 1);
    assert_eq!(history["dailyUsageBuckets"][0]["tokens"], 98);
    assert_eq!(history["partial"], false);
    db.execute(
        "INSERT INTO gen_metadata VALUES(1,?)",
        [&[10u8, 12, 34, 10, 16, 40, 24, 7, 40, 2, 72, 3, 80, 4][..]],
    )?;
    let catalog = d.catalog()?;
    let stats = d.extra(
        "desktop/inspect",
        &json!({"section":"stats","threadId":"one"}),
        &catalog,
        true,
    )?;
    assert_eq!(stats["data"][1]["detail"], "输入 40 · 缓存 2 · 输出 7");
    Ok(())
}

#[test]
fn automations_exclude_arguments_and_invalid_cron() -> Result<()> {
    let f = Fixture::new()?;
    let d = &f.0;
    let folder = d.base.join("config/sidecars/daily");
    fs::create_dir_all(&folder)?;
    fs::write(
        folder.join("sidecar.json"),
        r#"{"builtin":"schedule","display_name":"Demo","args":["private-argument","private"]}"#,
    )?;
    fs::write(
        d.base.join("config/config.json"),
        r#"{"sidecars":{"daily":{"enabled":true,"projectId":"project","token":"secret"}}}"#,
    )?;
    let result = d.extra(
        "desktop/inspect",
        &json!({"section":"automations","threadId":"one"}),
        &d.catalog()?,
        true,
    )?;
    assert_eq!(result["data"][0], json!({"title":"Demo","detail":"已启用"}));
    assert_eq!(result["data"][1]["thread"], "one");
    assert!(!result.to_string().contains("secret") && !result.to_string().contains("private"));
    Ok(())
}

#[test]
fn shared_live_layouts_report_partial_history() -> Result<()> {
    let f = Fixture::new()?;
    let d = &f.0;
    let mut thread = d.catalog()?["threads"][0].clone();
    thread["status"]["type"] = json!("active");
    let (published, partial) = d.history_snapshot(&thread)?;
    assert!(!partial);
    let db = Connection::open(d.steps("one")?)?;
    let samples: Vec<Value> = serde_json::from_str(include_str!("../../fixtures/live-steps.json"))?;
    for sample in samples {
        db.execute("DELETE FROM steps WHERE idx>=2", [])?;
        db.execute(
            "INSERT INTO steps(idx,step_type,status,step_payload) VALUES(2,?,3,?)",
            params![
                sample["type"].as_i64(),
                hex::decode(string(&sample["hex"]))?
            ],
        )?;
        let (history, partial) = d.history_snapshot(&thread)?;
        assert_eq!(json!(partial), sample["partial"], "{}", sample["case"]);
        if partial {
            assert_eq!(history, published)
        }
    }
    db.execute(
        "ALTER TABLE steps RENAME COLUMN step_payload TO renamed",
        [],
    )?;
    assert_eq!(d.history_snapshot(&thread)?, (published, true));
    Ok(())
}

#[test]
fn changes_only_expose_opted_in_edits_for_readable_project_files() -> Result<()> {
    fn field(tag: u8, bytes: &[u8]) -> Vec<u8> {
        let mut v = vec![tag];
        let mut n = bytes.len();
        while n >= 128 {
            v.push((n as u8) | 128);
            n >>= 7;
        }
        v.push(n as u8);
        v.extend_from_slice(bytes);
        v
    }
    let f = Fixture::new()?;
    let d = &f.0;
    let path = d.base.join("demo.txt");
    fs::write(&path, "after")?;
    let args =
        json!({"Path":path,"Edits":[{"Target":"before","Replacement":"after"}],"Other":"private"});
    let meta = field(
        34,
        &[
            field(18, b"edit_file"),
            field(26, args.to_string().as_bytes()),
        ]
        .concat(),
    );
    let db = Connection::open(d.steps("one")?)?;
    db.execute(
        "INSERT INTO steps(idx,step_type,status,metadata) VALUES(2,132,3,?)",
        [meta],
    )?;
    let catalog = d.catalog()?;
    let inspect = |enabled| {
        d.extra(
            "desktop/inspect",
            &json!({"threadId":"one","section":"changes","includeEdits":enabled}),
            &catalog,
            true,
        )
    };
    assert!(inspect(false)?["data"][0]["diff"].is_null());
    let out = inspect(true)?;
    assert_eq!(out["data"][0]["diff"], "@@ 替换 1 @@\n-before\n+after\n");
    assert!(!out.to_string().contains("private"));
    fs::hard_link(&path, d.base.join("link"))?;
    assert!(inspect(true)?["data"][0]["diff"].is_null());
    Ok(())
}
