//! Android: the same calls through JNI (app.tubehaus.engine.ThCore in the app), answered as thn_call answers.

use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;

fn text(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(|x| x.into()).unwrap_or_default()
}

#[no_mangle]
pub extern "system" fn Java_app_tubehaus_engine_ThCore_init(mut env: JNIEnv, _: JClass, config: JString) {
    let c = text(&mut env, &config);
    crate::init(&c);
}

#[no_mangle]
pub extern "system" fn Java_app_tubehaus_engine_ThCore_call(mut env: JNIEnv, _: JClass, method: JString, args: JString) -> jstring {
    let (m, a) = (text(&mut env, &method), text(&mut env, &args));
    let out = crate::answer(&m, &a);
    env.new_string(out).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}
