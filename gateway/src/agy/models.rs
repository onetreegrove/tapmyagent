use super::*;
use std::collections::HashSet;

// Separate from the history cache so a slow CLI never blocks a conversation.
type Entry = (Instant, Result<Vec<Value>, &'static str>);
#[derive(Default)]
pub(super) struct Catalog(Mutex<Option<Entry>>);

impl Catalog {
    pub(super) fn read(&self, fetch: impl FnOnce() -> Result<Vec<u8>>) -> Result<Vec<Value>> {
        let mut cached = self.0.lock().unwrap();
        if cached.as_ref().is_none_or(|(at, result)| {
            at.elapsed() >= Duration::from_secs(if result.is_ok() { 60 } else { 5 })
        }) {
            let result = fetch()
                .map(|data| parse(&data))
                .map_err(|_| "无法读取 AGY 模型目录");
            *cached = Some((Instant::now(), result));
        }
        cached
            .as_ref()
            .unwrap()
            .1
            .clone()
            .map_err(anyhow::Error::msg)
    }
}

fn parse(data: &[u8]) -> Vec<Value> {
    let mut seen = HashSet::new();
    std::str::from_utf8(data)
        .unwrap_or_default()
        .lines()
        .filter_map(|line| {
            let (id, name) = line.split_once('\t')?;
            let name = name.trim();
            if !valid_model(id)
                || name.is_empty()
                || name.len() > 256
                || name.chars().any(char::is_control)
                || !seen.insert(id)
            {
                return None;
            }
            Some(json!({"id":id,"model":id,"displayName":name}))
        })
        .take(500)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_safe_unique_rows() {
        assert_eq!(
            parse(b"Fetching...\na:1\tA\na:1\tB\n--arg\tC\na b\tD\nx\tbad\tname\ny\t \n"),
            vec![json!({"id":"a:1","model":"a:1","displayName":"A"})]
        );
    }

    #[test]
    #[ignore = "queries the signed-in AGY CLI"]
    fn live_model_catalog() {
        let rows = Catalog::default().read(Desktop::model_output).unwrap();
        println!("AGY models: {}", rows.len());
        assert!(!rows.is_empty());
    }
}
