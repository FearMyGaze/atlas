use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const MAX_BUCKETS: usize = 10_000;
const STALE_AFTER: Duration = Duration::from_secs(10 * 60);

struct Bucket {
    tokens: f64,
    last_check: Instant,
}

/// Token bucket rate limiter. Each key gets its own bucket that refills
/// at a fixed rate up to a burst capacity.
pub struct Limiter {
    buckets: Arc<Mutex<HashMap<String, Bucket>>>,
    rate: f64,
    burst: f64,
}

impl Limiter {
    pub fn new(rate: f64, burst: i64) -> Arc<Self> {
        let limiter = Arc::new(Self {
            buckets: Arc::new(Mutex::new(HashMap::new())),
            rate,
            burst: burst as f64,
        });

        let buckets = Arc::clone(&limiter.buckets);
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            handle.spawn(async move {
                loop {
                    tokio::time::sleep(Duration::from_secs(5 * 60)).await;
                    let now = Instant::now();
                    if let Ok(mut map) = buckets.lock() {
                        map.retain(|_, b| now.duration_since(b.last_check) <= STALE_AFTER);
                    }
                }
            });
        }
        limiter
    }

    /// Returns true if a request for the given key is within the rate limit.
    pub fn allow(&self, key: &str) -> bool {
        let mut map = self.buckets.lock().unwrap_or_else(|e| e.into_inner());
        let now = Instant::now();
        let burst = self.burst;

        if !map.contains_key(key) && map.len() >= MAX_BUCKETS {
            // Drop stale entries first; if the table is still full, evict the
            // least-recently-used bucket so random keys cannot grow memory.
            map.retain(|_, b| now.duration_since(b.last_check) <= STALE_AFTER);
            if map.len() >= MAX_BUCKETS {
                if let Some(oldest_key) = map
                    .iter()
                    .min_by_key(|(_, b)| b.last_check)
                    .map(|(k, _)| k.clone())
                {
                    map.remove(&oldest_key);
                }
            }
        }

        let bucket = map.entry(key.to_string()).or_insert_with(|| Bucket {
            tokens: burst,
            last_check: now,
        });
        let elapsed = now.duration_since(bucket.last_check).as_secs_f64();
        bucket.last_check = now;
        bucket.tokens += elapsed * self.rate;
        if bucket.tokens > burst {
            bucket.tokens = burst;
        }
        if bucket.tokens >= 1.0 {
            bucket.tokens -= 1.0;
            true
        } else {
            false
        }
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.buckets
            .lock()
            .map(|m| m.len())
            .unwrap_or_else(|e| e.into_inner().len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn limits_and_refills() {
        let limiter = Limiter::new(0.0, 2);
        assert!(limiter.allow("ip:1"));
        assert!(limiter.allow("ip:1"));
        assert!(!limiter.allow("ip:1"));
        assert!(limiter.allow("ip:2"));
    }

    #[test]
    fn caps_bucket_map_size() {
        let limiter = Limiter::new(1.0, 1);
        for i in 0..(MAX_BUCKETS + 50) {
            let _ = limiter.allow(&format!("ip:{i}"));
        }
        assert!(limiter.len() <= MAX_BUCKETS);
    }
}
