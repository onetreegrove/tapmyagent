use super::*;
use rusqlite::OpenFlags;

// A few writes use INSERT ... VALUES without a column list, so check the
// original column order as well as the keys used for receipt deduplication.
fn columns(db: &Connection, table: &str, expected: &[&str], keys: usize) -> Result<()> {
    let mut query = db.prepare("SELECT name,pk FROM pragma_table_info(?1) ORDER BY cid")?;
    let mut rows = query.query([table])?;
    for (i, name) in expected.iter().enumerate() {
        let row = rows.next()?.context("缺少数据列")?;
        ensure!(
            row.get::<_, String>(0)? == *name
                && row.get::<_, usize>(1)? == if i < keys { i + 1 } else { 0 },
            "列顺序或主键不匹配"
        );
    }
    ensure!(rows.next()?.is_none(), "存在额外列");
    Ok(())
}

pub(super) fn check(c: &Config) -> Result<()> {
    if !exists(&c.state.join("devices.sqlite"))? {
        println!("尚无设备库，切换不会创建新库");
        return Ok(());
    }
    // macOS aliases /var to /private/var. Resolve only the parent so SQLite
    // still refuses a symlink substituted for the private database file.
    let path = c.database()?;
    let db = Connection::open_with_flags(
        c.state
            .canonicalize()?
            .join(path.file_name().context("设备库路径异常")?),
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )?;
    let tx = db.unchecked_transaction()?;
    ensure!(
        tx.query_row("PRAGMA quick_check(1)", [], |r| r.get::<_, String>(0))? == "ok",
        "设备库损坏"
    );
    columns(&tx, "pairing", &["hash", "role", "expires"], 1).context("配对表不兼容")?;
    columns(&tx, "device", &["id", "hash", "role", "created"], 1).context("设备表不兼容")?;
    let count: i64 = tx.query_row("SELECT count(*) FROM device", [], |r| r.get(0))?;
    ensure!(!tx.prepare("SELECT 1 FROM device WHERE
        typeof(id)!='text' OR typeof(hash)!='text' OR role IS NULL OR role NOT IN ('viewer','operator')
        OR length(id) IS NOT 16 OR length(hash) IS NOT 64 OR id GLOB '*[^0-9a-f]*' OR hash GLOB '*[^0-9a-f]*'
        OR typeof(created)!='integer'")?.exists([])?, "设备角色或授权记录无效");
    ensure!(
        !tx.prepare("SELECT hash FROM device GROUP BY hash HAVING count(*)>1")?
            .exists([])?,
        "存在重复的设备授权"
    );
    let mut pending = 0i64;
    let delivery = tx.table_exists(None, "agy_delivery")?;
    if delivery {
        columns(
            &tx,
            "agy_delivery",
            &[
                "device", "client", "thread", "project", "revision", "step", "digest", "status",
            ],
            2,
        )
        .context("AGY 回执表不兼容")?;
        ensure!(!tx.prepare("SELECT 1 FROM agy_delivery WHERE
            typeof(device)!='text' OR typeof(client)!='text' OR typeof(thread)!='text'
            OR status IS NULL OR status NOT IN ('sending','submitted','unknown','confirmed','cancelled','conflict')
            OR typeof(step) NOT IN ('integer','null')
            OR typeof(project) NOT IN ('text','null') OR typeof(revision) NOT IN ('text','null')
            OR typeof(digest) NOT IN ('text','null')")?.exists([])?, "AGY 回执记录无效");
        let filter = "FROM agy_delivery WHERE status IN ('sending','submitted','unknown')";
        pending = tx.query_row(&format!("SELECT count(*) {filter}"), [], |r| r.get(0))?;
        ensure!(
            !tx.prepare(&format!(
                "SELECT thread {filter} GROUP BY thread HAVING count(*)>1"
            ))?
            .exists([])?,
            "同一会话存在多条待核对回执，无法安全切换"
        );
    }
    if tx.table_exists(None, "agy_request")? {
        ensure!(delivery, "缺少对应的 AGY 回执表");
        columns(
            &tx,
            "agy_request",
            &["device", "client", "model", "created", "failure"],
            2,
        )
        .context("AGY 请求表不兼容")?;
        ensure!(
            !tx.prepare(
                "SELECT 1 FROM agy_request WHERE
            typeof(device)!='text' OR typeof(client)!='text' OR typeof(created)!='integer'
            OR typeof(model) NOT IN ('text','null') OR typeof(failure) NOT IN ('text','null')"
            )?
            .exists([])?,
            "AGY 请求记录无效"
        );
    }
    println!("设备 {count} 台，AGY 待核对回执 {pending} 条。切换不会重发消息。");
    Ok(())
}
