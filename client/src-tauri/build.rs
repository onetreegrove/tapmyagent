use std::{env, fs, path::PathBuf};

fn main() {
    tauri_build::build();
    println!("cargo:rerun-if-env-changed=TAURI_ANDROID_PROJECT_PATH");
    if let Some(project) = env::var_os("TAURI_ANDROID_PROJECT_PATH") {
        let dir = PathBuf::from(project).join("app/src/main/java/com/tapmyagent/mobile");
        for name in [
            "AndroidBridge.java",
            "DefaultNetwork.java",
            "DeviceFiles.java",
            "PickArgs.kt",
            "AppUpdates.java",
            "TaskAlerts.java",
            "TrackingService.java",
        ] {
            let dest = dir.join(name);
            println!("cargo:rerun-if-changed=mobile/{name}");
            println!("cargo:rerun-if-changed={}", dest.display());
            let source = fs::read_to_string(format!("mobile/{name}")).expect("read Android plugin");
            if fs::read_to_string(&dest).as_deref().ok() != Some(source.as_str()) {
                fs::create_dir_all(&dir).expect("create Android plugin source folder");
                fs::write(dest, source).expect("write Android permission plugin");
            }
        }
        tauri_utils::build::update_android_manifest(
            "tapmyagent-lan",
            "manifest",
            r#"<uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />"#
                .into(),
        )
        .expect("declare Android permissions");
        tauri_utils::build::update_android_manifest(
          "tapmyagent-tracking","application",
          r#"<service android:name="com.tapmyagent.mobile.TrackingService" android:exported="false" android:foregroundServiceType="dataSync" />"#.into()
        ).expect("declare Android tracking service");
    }
}
