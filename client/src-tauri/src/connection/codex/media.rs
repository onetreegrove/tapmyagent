use super::*;
use base64::{engine::general_purpose::STANDARD, Engine as _};

#[derive(Deserialize, Serialize)]
#[serde(tag = "type", rename_all = "lowercase", deny_unknown_fields)]
pub(crate) enum Media {
    Image { url: String },
    Audio { url: String },
}

pub(crate) fn check(files: &[Media]) -> Result<()> {
    let invalid = "附件格式无效，请重新选择图片或音频";
    let mut total = 0;
    if files.len() > 8 {
        return Err("最多选择 8 个附件");
    }
    for f in files {
        let url = match f {
            Media::Image { url } | Media::Audio { url } => url,
        };
        total += url.len();
        if total > 40 * 1024 * 1024 {
            return Err("附件编码后合计超过 40 MiB");
        }
        let (mime, raw) = url
            .strip_prefix("data:")
            .and_then(|s| s.split_once(";base64,"))
            .ok_or(invalid)?;
        let data = STANDARD.decode(raw).map_err(|_| invalid)?;
        if data.len() > 16 * 1024 * 1024 {
            return Err("单个附件超过 16 MiB");
        }
        let matches = match (f, mime) {
            (Media::Image { .. }, "image/png") => data.starts_with(b"\x89PNG\r\n\x1a\n"),
            (Media::Image { .. }, "image/jpeg") => data.starts_with(&[255, 216, 255]),
            (Media::Image { .. }, "image/gif") => {
                data.starts_with(b"GIF89a") || data.starts_with(b"GIF87a")
            }
            (Media::Image { .. }, "image/webp") => {
                data.starts_with(b"RIFF") && data.get(8..12) == Some(b"WEBP")
            }
            (Media::Audio { .. }, "audio/wav" | "audio/x-wav") => {
                data.starts_with(b"RIFF") && data.get(8..12) == Some(b"WAVE")
            }
            (Media::Audio { .. }, "audio/mpeg") => {
                data.starts_with(b"ID3")
                    || (data.len() > 2 && data[0] == 255 && data[1] & 224 == 224)
            }
            (Media::Audio { .. }, "audio/mp4") => data.get(4..8) == Some(b"ftyp"),
            (Media::Audio { .. }, "audio/ogg") => data.starts_with(b"OggS"),
            (Media::Audio { .. }, "audio/webm") => data.starts_with(&[26, 69, 223, 163]),
            _ => false,
        };
        if !matches {
            return Err(invalid);
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn media_never_passes_local_paths_or_remote_urls() {
        let url = "data:image/png;base64,iVBORw0KGgo=".to_owned();
        assert!(check(&[Media::Image { url: url.clone() }]).is_ok());
        assert!(check(&[Media::Audio { url }]).is_err());
        for bad in [
            "file:///tmp/a",
            "https://host/a",
            "data:image/png;base64,aaaa",
            "data:image/svg+xml;base64,YQ==",
        ] {
            assert!(check(&[Media::Image { url: bad.into() }]).is_err());
        }
        assert!(
            serde_json::from_value::<Media>(json!({"type":"localImage","path":"/other"})).is_err()
        );
    }
}
