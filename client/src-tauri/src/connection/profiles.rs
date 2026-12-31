use super::*;
use uuid::Uuid;

// Most recently selected first. IDs belong to a local pairing, not a server's
// device namespace. Two gateways can issue identical device and thread IDs.
#[derive(Default, Clone)]
pub(crate) struct Profiles(Vec<(String, Client)>);

impl Profiles {
    pub fn current(&self) -> Option<&Client> {
        self.0.first().map(|(_, c)| c)
    }
    pub fn current_mut(&mut self) -> Option<&mut Client> {
        self.0.first_mut().map(|(_, c)| c)
    }
    pub fn check(&self, profile: Option<&str>) -> Result<()> {
        if self.0.first().map(|(id, _)| id.as_str()) != profile {
            return Err("当前网关已切换，请重新打开会话");
        }
        Ok(())
    }
    // Resolve the caller's pairing and copy its client under the same lock.
    pub fn client(&self, profile: &str) -> Result<Client> {
        self.check(Some(profile))?;
        self.current().cloned().ok_or("请先配对")
    }
    pub fn available(&self, address: &str) -> Result<()> {
        let base = Url::parse(address).map_err(|_| "网关地址无效")?;
        if self.0.iter().any(|(_, c)| c.base == base) {
            return Err("此地址已配对，请在列表中切换");
        }
        Ok(())
    }
    pub fn add(&mut self, client: Client) {
        self.0.insert(0, (Uuid::new_v4().to_string(), client));
    }
    pub fn activate(&mut self, profile: &str) -> Result<()> {
        let index = self
            .0
            .iter()
            .position(|(id, _)| id == profile)
            .ok_or("没有此配对")?;
        self.0[..=index].rotate_right(1);
        Ok(())
    }
    pub fn remove_current(&mut self) {
        if !self.0.is_empty() {
            self.0.remove(0);
        }
    }
    pub fn info(&self) -> Option<Value> {
        let (id, current) = self.0.first()?;
        let mut info = current.info();
        info["profile"] = json!(id);
        info["others"]=Value::Array(self.0.iter().skip(1).map(|(id,c)|json!({
            "profile":id,"address":c.base.as_str(),"role":c.device["role"],"saved":c.saved,"pending":c.pending.is_some()
        })).collect());
        Some(info)
    }
    #[cfg(any(target_os = "android", test))]
    fn record(&self) -> Value {
        let records: Vec<_> = self
            .0
            .iter()
            .filter(|(_, c)| c.saved)
            .map(|(id, c)| {
                let mut v = c.credentials(&c.pem);
                v["profile"] = json!(id);
                v
            })
            .collect();
        json!({"version":2,"gateways":records})
    }
    #[cfg(any(target_os = "android", test))]
    pub fn restore(data: Value) -> Result<Self> {
        let mut profiles = Self::default();
        if data.get("version").is_none() {
            profiles.add(Client::restore(data)?);
            return Ok(profiles);
        }
        let err = "网关列表无效，请检查保存的配对";
        let rows = data["gateways"]
            .as_array()
            .filter(|rows| !rows.is_empty() && data["version"] == 2)
            .ok_or(err)?;
        for row in rows {
            let id = row["profile"]
                .as_str()
                .filter(|s| Uuid::parse_str(s).is_ok())
                .ok_or(err)?;
            if profiles.0.iter().any(|(known, _)| known == id) {
                return Err(err);
            }
            let client = Client::restore(row.clone())?;
            profiles.available(client.base.as_str())?;
            profiles.0.push((id.to_owned(), client));
        }
        Ok(profiles)
    }
    // Save one encrypted AtomicFile, so selection and all pending receipts
    // move together. A transient pairing must never enter the saved list.
    pub async fn persist(&self, _app: &tauri::AppHandle) -> Result<()> {
        #[cfg(target_os = "android")]
        {
            let record = self.record();
            let api = crate::android(_app);
            if record["gateways"].as_array().unwrap().is_empty() {
                api.run_mobile_plugin_async::<()>("forgetSession", json!({}))
                    .await
                    .map_err(|_| "无法移除本地凭据")?;
            } else {
                api.run_mobile_plugin_async::<()>("saveSession", record)
                    .await
                    .map_err(|_| "无法保存网关或发送记录，请先核对原会话")?;
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn entry(name: &str) -> Value {
        json!({"address":format!("wss://{name}"),"device":{"id":"b".repeat(16),"role":"operator"},"token":"a".repeat(64),"pem":""})
    }

    // Pin the decrypted 1000–1002 format independently of the current serializer.
    fn saved_v2() -> Value {
        json!({"version":2,"gateways":[
            {"profile":"00000000-0000-4000-8000-000000000001","address":"wss://first/",
             "device":{"id":"b".repeat(16),"role":"operator"},"token":"a".repeat(64),"pem":"",
             "pending":{"thread":"same","engine":"codex","text":"same message",
                        "clientId":"00000000-0000-4000-8000-000000000003","turnId":null,
                        "selection":{"model":"example","effort":"high"}}},
            {"profile":"00000000-0000-4000-8000-000000000002","address":"wss://second/",
             "device":{"id":"b".repeat(16),"role":"operator"},"token":"c".repeat(64),"pem":"",
             "pending":{"thread":"same","engine":"agy","text":"same message","revision":"rev",
                        "clientId":"00000000-0000-4000-8000-000000000004","turnId":"ack"}}
        ]})
    }

    #[test]
    fn v2_preserves_both_journals_across_selection_and_restart() {
        let data = saved_v2();
        let mut profiles = Profiles::restore(data.clone()).unwrap();
        assert_eq!(profiles.record(), data);
        let rows = &data["gateways"];
        profiles
            .activate(rows[1]["profile"].as_str().unwrap())
            .unwrap();
        let mut restored = Profiles::restore(profiles.record()).unwrap();
        assert_eq!(restored.info().unwrap()["pending"], rows[1]["pending"]);
        restored.current_mut().unwrap().pending = None;
        restored
            .activate(rows[0]["profile"].as_str().unwrap())
            .unwrap();
        let saved = restored.record();
        assert_eq!(saved["gateways"][0], rows[0]);
        assert!(saved["gateways"][1]["pending"].is_null());
        assert_eq!(saved["gateways"][1]["token"], rows[1]["token"]);
    }

    #[test]
    fn unsupported_format_or_broken_second_journal_rejects_the_whole_record() {
        for version in [json!(3), json!("2"), Value::Null] {
            let mut data = saved_v2();
            data["version"] = version;
            assert!(Profiles::restore(data).is_err());
        }
        for (key, invalid) in [("engine", json!("future")), ("clientId", Value::Null)] {
            let mut data = saved_v2();
            data["gateways"][1]["pending"][key] = invalid;
            assert!(Profiles::restore(data).is_err());
        }
    }
    #[test]
    fn migrate_switch_and_remove_without_crossing_credentials_or_pending() {
        let mut profiles = Profiles::restore(entry("first")).unwrap();
        let first = profiles.info().unwrap()["profile"]
            .as_str()
            .unwrap()
            .to_owned();
        profiles.current_mut().unwrap().pending =
            Some(Operation::new(Engine::Codex, "same".into(), "private draft".into()).unwrap());
        profiles.add(Client::restore(entry("second")).unwrap());
        let info = profiles.info().unwrap();
        assert!(info["pending"].is_null());
        assert_eq!(info["others"][0]["pending"], true);
        assert!(!info.to_string().contains("private draft"));
        assert!(!info.to_string().contains(&"a".repeat(64)));
        assert!(profiles.client(&first).is_err());
        assert!(profiles.available("wss://FIRST:443/").is_err());
        let mut profiles = Profiles::restore(profiles.record()).unwrap();
        profiles.activate(&first).unwrap();
        assert_eq!(
            profiles.client(&first).unwrap().base.as_str(),
            "wss://first/"
        );
        assert_eq!(profiles.info().unwrap()["pending"]["text"], "private draft");
        profiles.remove_current();
        let restored = Profiles::restore(profiles.record()).unwrap();
        assert_eq!(restored.info().unwrap()["address"], "wss://second/");
        assert!(restored.info().unwrap()["pending"].is_null());
    }
    #[test]
    fn temporary_profiles_and_invalid_lists() {
        let mut p = Profiles::restore(entry("saved")).unwrap();
        let mut tmp = Client::restore(entry("temporary")).unwrap();
        tmp.saved = false;
        p.add(tmp);
        assert!(!p.record().to_string().contains("temporary"));
        let mut data = p.record();
        let copy = data["gateways"][0].clone();
        data["gateways"].as_array_mut().unwrap().push(copy);
        assert!(Profiles::restore(data).is_err());
    }
}
