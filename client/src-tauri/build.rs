use std::{env, fs, path::PathBuf};

fn main() {
    tauri_build::build();
    println!("cargo:rerun-if-env-changed=TAURI_ANDROID_PROJECT_PATH");
    if let Some(project) = env::var_os("TAURI_ANDROID_PROJECT_PATH") {
        let dir = PathBuf::from(project).join("app/src/main/java/com/tapmyagent/mobile");
        let dest = dir.join("AndroidBridge.java");
        println!("cargo:rerun-if-changed=mobile/AndroidBridge.java");
        println!("cargo:rerun-if-changed={}", dest.display());
        let source = include_str!("mobile/AndroidBridge.java");
        if fs::read_to_string(&dest).as_deref().ok() != Some(source) {
            fs::create_dir_all(dir).expect("create Android plugin source folder");
            fs::write(dest, source).expect("write Android permission plugin");
        }
        tauri_utils::build::update_android_manifest(
            "tapmyagent-lan",
            "manifest",
            r#"<uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />"#.into(),
        )
        .expect("declare local network permission");
    }
}
