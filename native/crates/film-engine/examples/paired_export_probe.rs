use film_engine::mobile;
use serde_json::Value;
use std::{env, fs, path::Path};
fn main() {
    let a: Vec<_> = env::args().collect();
    assert_eq!(a.len(), 3, "usage: paired_export_probe APP_ROOT cases.json");
    let app = Path::new(&a[1]);
    let data = app.join("files/engine-data");
    let cases: Value = serde_json::from_slice(&fs::read(&a[2]).unwrap()).unwrap();
    let handle = mobile::create(data.to_str().unwrap()).unwrap();
    let engine = mobile::get(handle).unwrap();
    let mut failed = false;
    for row in cases.as_array().unwrap() {
        let key = row["name"].as_str().unwrap();
        let input = app.join("cache").join(row["input"].as_str().unwrap());
        let out = app.join("cache").join(format!("{key}.fr-linear-rgb"));
        if out.exists() { fs::remove_file(&out).unwrap(); }
        let settings = mobile::MobileParams::parse(&row["fr"].to_string()).unwrap();
        match mobile::export(&engine, 0, input.to_str().unwrap(), out.to_str().unwrap(),
            row["w"].as_i64().unwrap() as i32, row["h"].as_i64().unwrap() as i32, &settings) {
            Ok(metrics) => println!("{key} ok {}x{} grain={} lut={} backend={:?}", metrics.width,
                metrics.height, metrics.grain_mode, metrics.lut_storage_bytes, metrics.gpu.backend),
            Err(e) => {failed=true;eprintln!("{key} {} {}",e.code,e.message);}
        }
    }
    mobile::destroy(handle);
    assert!(!failed);
}
