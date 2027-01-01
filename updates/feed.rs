// Shared by the Mac CLI and the Android bridge. Release metadata is only a
// discovery hint. Never accept download URLs or filenames from a manifest.
use aws_lc_rs::signature::{UnparsedPublicKey, RSA_PKCS1_2048_8192_SHA256};
use base64::{engine::general_purpose::STANDARD, Engine as _};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::io::Read;

type Result<T> = std::result::Result<T, &'static str>;
pub const LIST: &str = "https://api.github.com/repos/onetreegrove/tapmyagent/releases?per_page=30";
const ROOT: &str = "https://github.com/onetreegrove/tapmyagent/releases/download";
pub const LIST_LIMIT: usize = 4_000_000;
pub const META_LIMIT: usize = 65_536;
pub const PACKAGE_LIMIT: usize = 200_000_000;
const INVALID: &str = "更新清单与产品、版本或包摘要不匹配";
const SIGNATURE: &str = "更新签名无效，已停止更新";

#[derive(Clone, Copy, Debug)]
#[allow(dead_code)] // Each binary uses one platform.
pub enum Target {
    Android(u64),
    Mac(&'static str),
}

#[derive(Debug)]
pub struct Release {
    pub version: String,
    pub code: u64,
    root: String,
    filename: String,
    target: Target,
}
#[derive(Debug)]
pub struct Offer {
    pub release: Release,
    pub notes: String,
    digest: String,
}

fn number(s: &str, max: usize) -> Option<u64> {
    if s.len() > max
        || (s.len() > 1 && s.starts_with('0'))
        || !s.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    s.parse().ok()
}

fn version(s: &str) -> Option<u64> {
    let (base, stage) = match s.split_once("-rc.") {
        Some((base, rc)) => (base, number(rc, 2).filter(|i| (1..99).contains(i))?),
        None => (s, 99),
    };
    let mut parts = base.split('.');
    let major = number(parts.next()?, 2)?;
    let minor = number(parts.next()?, 3)?;
    let patch = number(parts.next()?, 3)?;
    parts
        .next()
        .is_none()
        .then_some(((major * 1000 + minor) * 1000 + patch) * 100 + stage)
}

pub fn latest(list: &[u8], current: &str, target: Target) -> Result<Option<Release>> {
    let installed = version(current).ok_or("当前版本号无效")?;
    if list.len() > LIST_LIMIT {
        return Err("更新列表过大");
    }
    let rows: Vec<Value> = serde_json::from_slice(list).map_err(|_| "更新列表无效")?;
    Ok(rows
        .iter()
        .filter_map(|row| {
            let tag = row["tag_name"].as_str()?;
            let (v, code, filename) = match target {
                Target::Android(old) => {
                    let (v, build) = tag.strip_prefix("tauri-android-v")?.rsplit_once('-')?;
                    let code = number(build, 10)?;
                    if code <= old || code > 2_100_000_000 {
                        return None;
                    }
                    (v, code, format!("TapMyAgent-{v}-{code}-arm64.apk"))
                }
                Target::Mac(arch) => {
                    let v = tag.strip_prefix("tauri-gateway-v")?;
                    let code = version(v)?;
                    if code <= installed {
                        return None;
                    }
                    (v, code, format!("TapMyAgent-Mac-{v}-{arch}.pkg"))
                }
            };
            if row["draft"] != false
                || !row["prerelease"].is_boolean()
                || version(v)? < installed
                || (!current.contains("-rc.") && (row["prerelease"] != false || v.contains("-rc.")))
            {
                return None;
            }
            let assets = row["assets"].as_array()?;
            for name in ["update.json", &filename] {
                if !assets.iter().any(|a| a["name"] == name) {
                    return None;
                }
            }
            Some(Release {
                version: v.into(),
                code,
                root: format!("{ROOT}/{tag}"),
                filename,
                target,
            })
        })
        .max_by_key(|r| r.code))
}

fn authenticate(envelope: &[u8], public: &str) -> Result<Value> {
    if envelope.len() > META_LIMIT {
        return Err(INVALID);
    }
    let data: Value = serde_json::from_slice(envelope).map_err(|_| INVALID)?;
    let decode = |v: &str| STANDARD.decode(v).map_err(|_| SIGNATURE);
    let payload = decode(data["payload"].as_str().ok_or(INVALID)?)?;
    let sig = decode(data["signature"].as_str().ok_or(INVALID)?)?;
    UnparsedPublicKey::new(&RSA_PKCS1_2048_8192_SHA256, decode(public.trim())?)
        .verify(&payload, &sig)
        .map_err(|_| SIGNATURE)?;
    serde_json::from_slice(&payload).map_err(|_| INVALID)
}

impl Release {
    pub fn manifest_url(&self) -> String {
        format!("{}/update.json", self.root)
    }
    pub fn verify(self, envelope: &[u8]) -> Result<Offer> {
        self.validate(authenticate(envelope, include_str!("public.b64"))?)
    }
    #[cfg(test)]
    pub(crate) fn verify_fixture(self, envelope: &[u8], key: &str) -> Result<Offer> {
        self.validate(authenticate(envelope, key)?)
    }
    fn validate(self, payload: Value) -> Result<Offer> {
        let (product, key) = match self.target {
            Target::Android(_) => ("com.tapmyagent.client", "android"),
            Target::Mac(arch) => ("tapmyagent-gateway", arch),
        };
        let digest = payload[key].as_str().ok_or(INVALID)?;
        let notes = payload["notes"].as_str().ok_or(INVALID)?;
        if payload["product"] != product
            || payload["version"] != self.version
            || payload["code"].as_u64() != Some(self.code)
            || digest.len() != 64
            || !digest
                .bytes()
                .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
            || notes.chars().count() > 3500
        {
            return Err(INVALID);
        }
        Ok(Offer {
            release: self,
            notes: notes.to_owned(),
            digest: digest.to_owned(),
        })
    }
}
impl Offer {
    pub fn package_url(&self) -> String {
        format!("{}/{}", self.release.root, self.release.filename)
    }
    pub fn verify_package(&self, input: impl Read) -> Result<()> {
        let mut hash = Sha256::new();
        let n = std::io::copy(&mut input.take(PACKAGE_LIMIT as u64 + 1), &mut hash)
            .map_err(|_| "无法读取安装包")?;
        if n == 0 || n > PACKAGE_LIMIT as u64 || format!("{:x}", hash.finalize()) != self.digest {
            return Err("安装包摘要或大小不匹配，已停止更新");
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    fn row(v: &str, code: u64) -> Value {
        json!({"tag_name":format!("tauri-android-v{v}-{code}"),"draft":false,"prerelease":false,
         "assets":[{"name":"update.json"},{"name":format!("TapMyAgent-{v}-{code}-arm64.apk")}]})
    }
    fn android(list: Vec<Value>) -> Option<Release> {
        latest(
            &serde_json::to_vec(&list).unwrap(),
            "0.1.1",
            Target::Android(1001),
        )
        .unwrap()
    }
    #[test]
    fn mac_selects_matching_architecture_and_channel() {
        let releases = json!([{"tag_name":"tauri-gateway-v0.2.0-rc.5","draft":false,"prerelease":true,
            "assets":[{"name":"update.json"},{"name":"TapMyAgent-Mac-0.2.0-rc.5-arm64.pkg"}]}]);
        let bytes = serde_json::to_vec(&releases).unwrap();
        assert!(LIST.starts_with("https://api.github.com/"));
        let mac = |v, arch| latest(&bytes, v, Target::Mac(arch)).unwrap();
        assert!(mac("0.1.0", "arm64").is_none());
        assert!(mac("0.2.0-rc.5", "arm64").is_none());
        assert!(mac("0.2.0-rc.4", "x86_64").is_none());
        let release = mac("0.2.0-rc.4", "arm64").unwrap();
        assert!(release
            .manifest_url()
            .ends_with("tauri-gateway-v0.2.0-rc.5/update.json"));
        let offer = release
            .validate(
                json!({"product":"tapmyagent-gateway","version":"0.2.0-rc.5",
            "code":200005,"arm64":"0".repeat(64),"notes":""}),
            )
            .unwrap();
        assert!(offer
            .package_url()
            .ends_with("TapMyAgent-Mac-0.2.0-rc.5-arm64.pkg"));
    }
    #[test]
    fn channel_and_rollback_rules() {
        let mut draft = row("0.1.3", 1010);
        draft["draft"] = json!(true);
        let mut pre = row("0.1.4", 1011);
        pre["prerelease"] = json!(true);
        let mut wrong = row("0.1.5", 1012);
        wrong["tag_name"] = json!("v0.1.5");
        assert!(android(vec![
            draft,
            pre,
            wrong,
            row("0.1.2-rc.1", 1013),
            row("../v", 2000),
            row("0.1.0", 1100),
            row("0.1.5", 1001)
        ])
        .is_none());
        assert_eq!(
            android(vec![row("0.1.2", 1004), row("0.1.1", 1002)])
                .unwrap()
                .code,
            1004
        );
        assert_eq!(version("0.2.0-rc.4"), Some(200004));
        assert_eq!(version("0.2.0"), Some(200099));
        assert_eq!(version("0.2.0-rc.99"), None);
    }
    #[test]
    fn main_public_key_and_tampered_payload() {
        for (valid, payload) in [(true, r#"{"test":true}"#), (false, r#"{"test":false}"#)] {
            let envelope = json!({"payload":STANDARD.encode(payload),"signature":include_str!("fixture.sig").trim()});
            let bytes = serde_json::to_vec(&envelope).unwrap();
            assert_eq!(
                authenticate(&bytes, include_str!("public.b64")).is_ok(),
                valid
            );
            assert!(android(vec![row("0.1.2", 1002)])
                .unwrap()
                .verify(&bytes)
                .is_err());
        }
    }
    #[test]
    fn identity_version_and_package_are_bound() {
        let release = || android(vec![row("0.1.1", 1002)]).unwrap();
        let manifest = json!({"product":"com.tapmyagent.client","version":"0.1.1","code":1002,
            "android":format!("{:x}",Sha256::digest(b"package")),"notes":"QA"});
        for (field, value) in [
            ("product", json!("com.tapmyagent.android")),
            ("code", json!(1003)),
            ("version", json!("0.1.2")),
            ("android", json!("bad")),
        ] {
            let mut invalid = manifest.clone();
            invalid[field] = value;
            assert!(release().validate(invalid).is_err());
        }
        let offer = release().validate(manifest).unwrap();
        assert!(offer
            .package_url()
            .ends_with("/tauri-android-v0.1.1-1002/TapMyAgent-0.1.1-1002-arm64.apk"));
        assert_eq!(offer.notes, "QA");
        assert!(release().verify_fixture(b"{}", "").is_err());
        assert!(offer.verify_package(&b"package"[..]).is_ok());
        assert!(offer.verify_package(&b"tampered"[..]).is_err());
    }
}
