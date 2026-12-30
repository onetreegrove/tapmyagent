// Only closed categories and counts may cross the diagnostic boundary.
use std::{
    collections::HashMap,
    fmt,
    time::{Duration, Instant},
};

#[derive(Debug, Copy, Clone, Eq, PartialEq, Hash)]
pub(super) enum Outcome {
    Tls,
    TlsTimeout,
    Upgrade,
    UpgradeTimeout,
    Authorization,
    Upstream,
    Timeout,
    Closed,
    Protocol,
    Capacity,
    Task,
    Transport,
}

#[derive(Debug)]
pub(super) struct Upstream;
impl fmt::Display for Upstream {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("upstream")
    }
}
impl Outcome {
    pub(super) fn classify(err: &anyhow::Error) -> Self {
        if err.is::<tokio::time::error::Elapsed>() {
            Self::Timeout
        } else if err.is::<Upstream>() {
            Self::Upstream
        } else {
            Self::Transport
        }
    }
}

#[derive(Default)]
pub(super) struct Counters(HashMap<Outcome, (u64, Option<Instant>)>);
impl Counters {
    pub(super) fn record(&mut self, outcome: Outcome) {
        if let Some(line) = self.sample(outcome, Instant::now()) {
            eprintln!("{} {line}", chrono::Local::now().to_rfc3339());
        }
    }
    fn sample(&mut self, outcome: Outcome, now: Instant) -> Option<String> {
        let (count, last) = self.0.entry(outcome).or_default();
        *count = count.saturating_add(1);
        if last.is_some_and(|t| now.duration_since(t) < Duration::from_secs(60)) {
            return None;
        }
        *last = Some(now);
        Some(format!("gateway outcome={outcome:?} total={count}"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn totals_are_independent_throttled_and_redacted() {
        let err = anyhow::anyhow!("Bearer secret /private/user message").context(Upstream);
        let mut counters = Counters::default();
        let t = Instant::now();
        assert_eq!(
            counters.sample(Outcome::classify(&err), t).unwrap(),
            "gateway outcome=Upstream total=1"
        );
        assert!(counters.sample(Outcome::Upstream, t).is_none());
        for item in [
            Outcome::Authorization,
            Outcome::Tls,
            Outcome::TlsTimeout,
            Outcome::Upgrade,
            Outcome::UpgradeTimeout,
            Outcome::Timeout,
            Outcome::Closed,
        ] {
            assert!(counters.sample(item, t).unwrap().ends_with("total=1"));
        }
        assert_eq!(
            counters
                .sample(Outcome::Upstream, t + Duration::from_secs(60))
                .unwrap(),
            "gateway outcome=Upstream total=3"
        );
    }
}
