//! Small offline starter list. Only match complete DNS labels, never substrings.
//! Keep lookup cost proportional to the number of labels, not the list size.
use std::{collections::HashSet, sync::LazyLock};

static BLOCKED: LazyLock<HashSet<&'static str>> = LazyLock::new(|| {
    include_str!("ad_domains.txt")
        .split_ascii_whitespace()
        .collect()
});

pub fn blocked(host: &str) -> bool {
    let name = host.trim_end_matches('.').to_ascii_lowercase();
    let mut suffix = name.as_str();
    while suffix.contains('.') {
        if BLOCKED.contains(suffix) {
            return true;
        }
        let Some((_, rest)) = suffix.split_once('.') else {
            break;
        };
        suffix = rest;
    }
    false
}

#[test]
fn label_boundaries() {
    assert!(blocked("Ads.DoubleClick.NET."));
    assert!(blocked("google-analytics.com"));
    assert!(!blocked("notdoubleclick.net"));
    assert!(!blocked("doubleclick.net.example.org"));
    assert!(!blocked("google.com"));
    assert!(!blocked("192.0.2.1"));
}
