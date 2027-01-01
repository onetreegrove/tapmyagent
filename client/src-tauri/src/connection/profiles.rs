use super::*;
use proxy::Proxy;
use uuid::Uuid;

// Most recently selected first. IDs belong to a local pairing, not a server's
// device namespace. Two gateways can issue identical device and thread IDs.
#[derive(Default, Clone)]
pub(crate) struct Profiles(Vec<(String, Client)>, Vec<Arc<Proxy>>);

impl Profiles {
    #[cfg(target_os = "android")]
    pub(crate) fn active_pairing(&self) -> Option<(&str, &Client)> {
        self.0.first().map(|(id, client)| (id.as_str(), client))
    }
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
        if let Some(old) = self.current_mut() {
            old.pool = Arc::default();
        }
        self.0.insert(0, (Uuid::new_v4().to_string(), client));
    }
    pub fn activate(&mut self, profile: &str) -> Result<()> {
        let index = self
            .0
            .iter()
            .position(|(id, _)| id == profile)
            .ok_or("没有此配对")?;
        if index != 0 {
            self.0[0].1.pool = Arc::default();
            self.0[..=index].rotate_right(1);
        }
        Ok(())
    }
    pub fn remove_current(&mut self) {
        if !self.0.is_empty() {
            let (_, removed) = self.0.remove(0);
            if let Some(proxy) = removed.proxy {
                if self.bound(&proxy.id).next().is_none() {
                    self.1.retain(|p| p.id != proxy.id);
                }
            }
            if self.0.is_empty() {
                self.1.clear();
            }
        }
    }

    fn bound<'a>(&'a self, id: &'a str) -> impl Iterator<Item = &'a Client> {
        self.0
            .iter()
            .map(|(_, c)| c)
            .filter(move |c| c.proxy.as_ref().is_some_and(|p| p.id == id))
    }
    pub(crate) fn resolve_proxy(&self, id: Option<&str>) -> Result<Option<Arc<Proxy>>> {
        id.map(|id| {
            self.1
                .iter()
                .find(|p| p.id == id)
                .cloned()
                .ok_or("代理不存在，请重新选择")
        })
        .transpose()
    }
    fn proxy_view(&self) -> Value {
        let rows: Vec<_> = self
            .1
            .iter()
            .map(|p| {
                let mut row = p.summary();
                row["bound"] = json!(self
                    .bound(&p.id)
                    .map(|c| c.base.as_str())
                    .collect::<Vec<_>>());
                row["saved"] = json!(self.bound(&p.id).any(|c| c.saved));
                row
            })
            .collect();
        json!({"rows":rows,"current":self.current().and_then(|c|c.proxy.as_ref().map(|p|&p.id))})
    }
    fn change_proxy(&mut self, action: Change) -> Result<()> {
        match action {
            Change::List => (),
            Change::Save { id, draft } => {
                let previous = self.resolve_proxy(id.as_deref())?;
                let proxy = Arc::new(Proxy::prepare(
                    id.unwrap_or_else(|| Uuid::new_v4().to_string()),
                    draft,
                    previous.as_deref(),
                )?);
                if let Some(slot) = self.1.iter_mut().find(|p| p.id == proxy.id) {
                    *slot = proxy.clone();
                    for (_, c) in &mut self.0 {
                        if c.proxy.as_ref().is_some_and(|p| p.id == proxy.id) {
                            c.set_proxy(Some(proxy.clone()));
                        }
                    }
                } else {
                    if self.1.len() >= 32 {
                        return Err("最多保存 32 个代理");
                    }
                    self.1.push(proxy);
                }
            }
            Change::Delete { id } => {
                self.resolve_proxy(Some(&id))?;
                if self.bound(&id).next().is_some() {
                    return Err("请先在已绑定的网关中显式切换代理或选择直连");
                }
                self.1.retain(|p| p.id != id);
            }
            Change::Bind { id } => {
                let proxy = self.resolve_proxy(Some(&id))?.ok_or("代理已移除")?;
                self.current_mut().ok_or("请先配对")?.set_proxy(Some(proxy));
            }
            Change::Direct => {
                self.current_mut().ok_or("请先配对")?.set_proxy(None);
            }
        }
        Ok(())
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
        // A v2 reader must never silently fall back to direct connections.
        let proxies: Vec<_> = self
            .1
            .iter()
            .filter(|p| self.bound(&p.id).any(|c| c.saved))
            .map(|p| p.as_ref())
            .collect();
        let records: Vec<_> = self
            .0
            .iter()
            .filter(|(_, c)| c.saved)
            .map(|(id, c)| {
                let mut v = c.credentials(&c.pem);
                v["profile"] = json!(id);
                // v3 distinguishes an explicit direct route from a missing binding.
                if !proxies.is_empty() {
                    v["proxyId"] = json!(c.proxy.as_ref().map(|p| &p.id));
                }
                v
            })
            .collect();
        if proxies.is_empty() {
            json!({"version":2,"gateways":records})
        } else {
            json!({"version":3,"gateways":records,"proxies":proxies})
        }
    }
    #[cfg(any(target_os = "android", test))]
    pub fn restore(data: Value) -> Result<Self> {
        let mut profiles = Self::default();
        if data.get("version").is_none() {
            if data.get("proxyId").is_some() || data.get("proxies").is_some() {
                return Err("网关列表无效");
            }
            profiles.add(Client::restore(data)?);
            return Ok(profiles);
        }
        let err = "网关列表无效，请检查保存的配对";
        let routed = data["version"] == 3;
        if routed != data.get("proxies").is_some() {
            return Err(err);
        }
        if routed {
            let entries = data["proxies"]
                .as_array()
                .filter(|a| !a.is_empty() && a.len() <= 32)
                .ok_or(err)?;
            for v in entries {
                let proxy = Proxy::restore(v.clone())?;
                if profiles.1.iter().any(|p| p.id == proxy.id) {
                    return Err(err);
                }
                profiles.1.push(Arc::new(proxy));
            }
        }
        let rows = data["gateways"]
            .as_array()
            .filter(|rows| !rows.is_empty() && (data["version"] == 2 || routed))
            .ok_or(err)?;
        for row in rows {
            let id = row["profile"]
                .as_str()
                .filter(|s| Uuid::parse_str(s).is_ok())
                .ok_or(err)?;
            if profiles.0.iter().any(|(known, _)| known == id) {
                return Err(err);
            }
            let mut client = Client::restore(row.clone())?;
            match (routed, row.get("proxyId")) {
                (false, None) | (true, Some(Value::Null)) => (),
                (true, Some(Value::String(id))) => {
                    client.set_proxy(profiles.resolve_proxy(Some(id))?)
                }
                _ => return Err(err),
            }
            profiles.available(client.base.as_str())?;
            profiles.0.push((id.to_owned(), client));
        }
        if profiles
            .1
            .iter()
            .any(|p| profiles.bound(&p.id).next().is_none())
        {
            return Err(err);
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

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase", deny_unknown_fields)]
pub(crate) enum Change {
    List,
    Save {
        id: Option<String>,
        draft: proxy::Draft,
    },
    Delete {
        id: String,
    },
    Bind {
        id: String,
    },
    Direct,
}

#[tauri::command]
pub(crate) async fn proxy_settings(
    _app: tauri::AppHandle,
    state: tauri::State<'_, crate::Session>,
    writer: tauri::State<'_, crate::turn::Writer>,
    profile: Option<String>,
    action: Change,
) -> Result<Value> {
    if matches!(action, Change::List) {
        let guard = state.lock().await;
        guard.check(profile.as_deref())?;
        return Ok(guard.proxy_view());
    }
    let _gate = writer
        .gate
        .try_write()
        .map_err(|_| "请先暂停跟踪或等待当前操作结束")?;
    let mut guard = state.lock().await;
    guard.check(profile.as_deref())?;
    let mut next = guard.clone();
    next.change_proxy(action)?;
    if next.0.iter().any(|(_, c)| c.saved) {
        next.persist(&_app).await?;
    }
    *guard = next;
    Ok(guard.proxy_view())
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

    #[test]
    fn saved_routes_preserve_journals_and_never_fall_back_to_direct() {
        let mut data = Profiles::restore(saved_v2()).unwrap();
        let original = data.record();
        let save = |id, name| {
            Change::Save{id, draft:serde_json::from_value(json!({
            "address":"https://proxy.example","auth":"bearer","name":name,"secret":"test-credential","headers":"X-Test: hidden"
        })).unwrap()}
        };
        data.change_proxy(save(None, "A")).unwrap();
        assert_eq!(data.record(), original);
        let id = data.1[0].id.clone();
        data.change_proxy(Change::Bind { id: id.clone() }).unwrap();
        let record = data.record();
        assert_eq!(record["version"], 3);
        assert_eq!(record["gateways"][1].get("proxyId"), Some(&Value::Null));
        let mut data = Profiles::restore(record.clone()).unwrap();
        assert_eq!(record, data.record());
        assert_eq!(data.proxy_view()["current"], id);
        assert!(data
            .change_proxy(Change::Delete { id: id.clone() })
            .is_err());
        let other = data.0[1].0.clone();
        data.activate(&other).unwrap();
        assert!(data.current().unwrap().proxy.is_none());
        data.change_proxy(Change::Bind { id: id.clone() }).unwrap();
        data.change_proxy(save(Some(id.clone()), "B")).unwrap();
        assert_eq!(data.bound(&id).count(), 2);
        for (_, c) in &data.0 {
            assert_eq!(c.proxy.as_ref().unwrap().summary()["name"], "B");
        }
        for s in ["test-credential", "hidden"] {
            assert!(!data.proxy_view().to_string().contains(s));
            assert!(!data.info().unwrap().to_string().contains(s));
        }
        let mut bad = data.record();
        bad["gateways"][0]
            .as_object_mut()
            .unwrap()
            .remove("proxyId");
        assert!(Profiles::restore(bad.clone()).is_err());
        bad["gateways"][0]["proxyId"] = json!("absent");
        assert!(Profiles::restore(bad).is_err());
        data.change_proxy(Change::Direct).unwrap();
        let first = data.0[1].0.clone();
        data.activate(&first).unwrap();
        data.change_proxy(Change::Direct).unwrap();
        data.change_proxy(Change::Delete { id: id.clone() })
            .unwrap();
        assert!(data.resolve_proxy(Some(&id)).is_err());
        assert_eq!(data.record(), original);
    }
}
