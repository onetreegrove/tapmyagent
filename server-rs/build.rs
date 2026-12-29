use std::{env, fs, path::PathBuf};

fn main() {
    println!("cargo:rerun-if-changed=../server/config.json");
    let mut defaults: serde_json::Value =
        serde_json::from_slice(&fs::read("../server/config.json").unwrap()).unwrap();
    if cfg!(feature = "distribution") {
        defaults["host"] = "127.0.0.1".into();
    }
    let path = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("defaults.json");
    fs::write(path, defaults.to_string()).unwrap();
}
