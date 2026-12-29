use super::*;
#[derive(Clone, Copy)]
enum Field<'a> {
    Number(u64),
    Data(&'a [u8]),
}
pub struct Fields<'a>(HashMap<u64, Field<'a>>);
impl<'a> Fields<'a> {
    pub fn bytes(&self, key: u64) -> &'a [u8] {
        match self.0.get(&key) {
            Some(Field::Data(d)) => d,
            _ => &[],
        }
    }
    pub fn nested(&self, key: u64) -> Result<Self> {
        parse(self.bytes(key))
    }
    pub fn string(&self, key: u64) -> &'a str {
        std::str::from_utf8(self.bytes(key)).unwrap_or_default()
    }
    pub fn count(&self, key: u64) -> u64 {
        match self.0.get(&key) {
            Some(Field::Number(n)) if *n < 100000000 => *n,
            _ => 0,
        }
    }
    pub fn model(&self) -> Option<String> {
        let id = self.string(19);
        ((1..=128).contains(&id.len())
            && id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"_.:-".contains(&b)))
        .then(|| id.to_string())
    }
    pub fn tokens(&self) -> Option<(u64, u64, u64)> {
        let (input, output, cached) = (self.count(2), self.count(3), self.count(5));
        (input + cached > 0 && output > 0 && self.count(9) + self.count(10) == output)
            .then_some((input, output, cached))
    }
}
fn integer(raw: &mut &[u8]) -> Result<u64> {
    let mut value = 0;
    for i in 0..10 {
        let (&b, rest) = raw.split_first().context("不完整的步骤元数据")?;
        *raw = rest;
        ensure!(i < 9 || b < 2);
        value |= u64::from(b & 127) << (7 * i);
        if b & 128 == 0 {
            return Ok(value);
        }
    }
    bail!("不完整的步骤元数据")
}
pub fn parse(mut raw: &[u8]) -> Result<Fields<'_>> {
    let mut fields = HashMap::new();
    while !raw.is_empty() {
        let tag = integer(&mut raw)?;
        let key = tag >> 3;
        ensure!(key > 0);
        match tag & 7 {
            0 => {
                fields.insert(key, Field::Number(integer(&mut raw)?));
            }
            1 => raw = raw.get(8..).context("无效字段")?,
            5 => raw = raw.get(4..).context("无效字段")?,
            2 => {
                let n = usize::try_from(integer(&mut raw)?)?;
                let (data, rest) = raw.split_at_checked(n).context("不完整的步骤")?;
                raw = rest;
                fields.insert(key, Field::Data(data));
            }
            _ => bail!("未知字段类型"),
        }
    }
    Ok(Fields(fields))
}
pub fn visible(raw: &[u8]) -> Result<&str> {
    let f = parse(raw)?.nested(20)?;
    let a = f.bytes(1);
    ensure!(a.len() <= 512000 && a == f.bytes(8));
    Ok(std::str::from_utf8(a)?)
}
pub fn usage(raw: &[u8]) -> Option<(i64, u64)> {
    let f = parse(raw).ok()?;
    let time = f.nested(1).ok()?;
    let Field::Number(at) = *time.0.get(&1)? else {
        return None;
    };
    let (i, o, c) = f.nested(9).ok()?.tokens()?;
    (at <= 9007199254740991).then_some((at as i64, i + o + c))
}
