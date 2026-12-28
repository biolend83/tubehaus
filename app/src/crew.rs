//! Several things at once, but not all of them.
use std::future::Future;
use std::sync::Arc;

use tokio::sync::Semaphore;
use tokio::task::JoinSet;

/// Does `f` for each, at most `most` at a time. The answers come in the order of what was given.
pub async fn each<T, R, F>(most: usize, of: impl IntoIterator<Item = T>, f: impl Fn(T) -> F) -> Vec<R>
where F: Future<Output = R> + Send + 'static, R: Send + 'static {
    let turn = Arc::new(Semaphore::new(most));
    let mut all = JoinSet::new();
    for (i, x) in of.into_iter().enumerate() {
        let (turn, job) = (turn.clone(), f(x));
        all.spawn(async move {
            let _turn = turn.acquire().await;
            (i, job.await)
        });
    }
    let mut done = Vec::new();
    while let Some(r) = all.join_next().await { if let Ok(r) = r { done.push(r); } }
    done.sort_by_key(|r| r.0);
    done.into_iter().map(|r| r.1).collect()
}

#[cfg(test)]
mod tests {
    #[tokio::test]
    async fn in_order() {
        let got = super::each(2, 0..5u64, |n| async move { tokio::time::sleep(std::time::Duration::from_millis(10 - n)).await; n * 2 }).await;
        assert_eq!(got, [0, 2, 4, 6, 8]);
    }
}
