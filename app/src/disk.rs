//! A file of this computer's as an answer, whole or a part of it: read as it is sent, however long it is.
use std::path::Path;

use bytes::Bytes;
use hyper::StatusCode;
use hyper::body::Frame;
use hyper::header::{ACCEPT_RANGES, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, HeaderValue};
use tokio::io::{AsyncReadExt, AsyncSeekExt, SeekFrom};

use crate::deliver::{flow, range};
use crate::serve::{Answer, full};

/// Read at a time.
const SOME: u64 = 1 << 20;

/// None: there is no such file.
pub async fn send(at: &Path, kind: &'static str, asked: Option<&str>) -> Option<Answer> {
    let mut f = tokio::fs::File::open(at).await.ok()?;
    let size = f.metadata().await.ok().filter(std::fs::Metadata::is_file)?.len();
    let Some((start, end)) = range(asked, size) else {
        let mut a = Answer::new(full(Bytes::new()));
        *a.status_mut() = StatusCode::RANGE_NOT_SATISFIABLE;
        if let Ok(v) = HeaderValue::from_str(&format!("bytes */{size}")) { a.headers_mut().insert(CONTENT_RANGE, v); }
        return Some(a);
    };
    f.seek(SeekFrom::Start(start)).await.ok()?;
    let parts = futures_util::stream::unfold(Some((f, end - start + 1)), |state| async move {
        let (mut f, left) = state?;
        if left == 0 { return None; }
        let mut b = vec![0; left.min(SOME) as usize];
        match f.read_exact(&mut b).await {
            Ok(_) => { let left = left - b.len() as u64; Some((Ok(Frame::data(b.into())), Some((f, left)))) }
            Err(e) => Some((Err(e.into()), None)),
        }
    });
    let mut a = Answer::new(flow(parts));
    let h = a.headers_mut();
    h.insert(CONTENT_TYPE, HeaderValue::from_static(kind));
    h.insert(CONTENT_LENGTH, (end - start + 1).into());
    h.insert(ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    if asked.is_some() {
        if let Ok(v) = HeaderValue::from_str(&format!("bytes {start}-{end}/{size}")) { h.insert(CONTENT_RANGE, v); }
        *a.status_mut() = StatusCode::PARTIAL_CONTENT;
    }
    Some(a)
}
