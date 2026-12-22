use std::cell::Cell;
use std::collections::VecDeque;

use crate::backend::TokenId;

const MAX_USER_SNAPSHOTS: usize = 3;
const END_SNAP_INDEX: usize = usize::MAX;

#[derive(Clone)]
pub(crate) struct Snapshot {
    pub tokens: Vec<TokenId>,
    pub state: Vec<u8>,
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Reuse {
    None,
    Live { keep: usize },
    Snapshot { index: usize, keep: usize },
}

struct UserEntry {
    snap: Snapshot,
    last_used: Cell<u64>,
    from_disk: bool,
    keep_prompt: bool,
}

pub(crate) struct PromptCache {
    user_snaps: VecDeque<UserEntry>,
    end_snap: Option<Snapshot>,
    max_bytes: usize,
    clock: Cell<u64>,
}

#[cfg_attr(not(feature = "native"), allow(dead_code))]
impl PromptCache {
    pub(crate) fn new(max_bytes: usize) -> Self {
        Self {
            user_snaps: VecDeque::new(),
            end_snap: None,
            max_bytes,
            clock: Cell::new(0),
        }
    }

    fn tick(&self) -> u64 {
        let next = self.clock.get().wrapping_add(1);
        self.clock.set(next);
        next
    }

    fn is_strict_prefix(prefix: &[TokenId], prompt: &[TokenId]) -> bool {
        !prefix.is_empty() && prefix.len() < prompt.len() && prompt.starts_with(prefix)
    }

    pub(crate) fn choose(&self, prompt: &[TokenId], live: &[TokenId]) -> Reuse {
        let live_keep = if Self::is_strict_prefix(live, prompt) {
            Some(live.len())
        } else {
            None
        };

        let mut best_snap: Option<(usize, usize)> = None;
        for (idx, entry) in self.user_snaps.iter().enumerate() {
            let len = entry.snap.tokens.len();
            if Self::is_strict_prefix(&entry.snap.tokens, prompt)
                && best_snap.is_none_or(|(_, best)| len > best)
            {
                best_snap = Some((idx, len));
            }
        }
        if let Some(end) = &self.end_snap {
            let len = end.tokens.len();
            if Self::is_strict_prefix(&end.tokens, prompt)
                && best_snap.is_none_or(|(_, best)| len > best)
            {
                best_snap = Some((END_SNAP_INDEX, len));
            }
        }

        match (live_keep, best_snap) {
            (Some(lk), Some((_, sk))) if lk >= sk => Reuse::Live { keep: lk },
            (Some(lk), None) => Reuse::Live { keep: lk },
            (_, Some((index, keep))) => {
                if index != END_SNAP_INDEX {
                    self.user_snaps[index].last_used.set(self.tick());
                }
                Reuse::Snapshot { index, keep }
            }
            (None, None) => Reuse::None,
        }
    }

    pub(crate) fn snapshot(&self, index: usize) -> &Snapshot {
        if index == END_SNAP_INDEX {
            self.end_snap.as_ref().expect("end snapshot missing")
        } else {
            &self.user_snaps[index].snap
        }
    }

    pub(crate) fn has(&self, tokens: &[TokenId]) -> bool {
        self.user_snaps.iter().any(|e| e.snap.tokens == tokens)
            || self.end_snap.as_ref().is_some_and(|e| e.tokens == tokens)
    }

    fn evict_lru_user(&mut self) -> bool {
        let pos = self
            .user_snaps
            .iter()
            .enumerate()
            .filter(|(_, e)| !e.keep_prompt)
            .min_by_key(|(_, e)| e.last_used.get())
            .or_else(|| {
                self.user_snaps
                    .iter()
                    .enumerate()
                    .min_by_key(|(_, e)| e.last_used.get())
            })
            .map(|(i, _)| i);
        let Some(pos) = pos else {
            return false;
        };
        self.user_snaps.remove(pos);
        true
    }

    fn enforce_limits(&mut self) {
        while self.user_snaps.len() > MAX_USER_SNAPSHOTS {
            if !self.evict_lru_user() {
                break;
            }
        }
        while self.total_bytes() > self.max_bytes {
            if !self.evict_lru_user() {
                break;
            }
        }
    }

    fn clear_keep_prompt(&mut self) {
        for entry in &mut self.user_snaps {
            entry.keep_prompt = false;
        }
    }

    #[cfg(test)]
    pub(crate) fn insert_user(&mut self, snap: Snapshot) {
        self.insert_user_inner(snap, false, false);
    }

    pub(crate) fn insert_user_with_keep(&mut self, snap: Snapshot, keep_prompt: bool) {
        self.insert_user_inner(snap, false, keep_prompt);
    }

    pub(crate) fn insert_user_from_disk(&mut self, snap: Snapshot) {
        self.insert_user_inner(snap, true, true);
    }

    fn insert_user_inner(&mut self, snap: Snapshot, from_disk: bool, keep_prompt: bool) {
        if snap.tokens.is_empty() || snap.state.len() > self.max_bytes {
            return;
        }
        self.user_snaps.retain(|e| e.snap.tokens != snap.tokens);
        if self
            .end_snap
            .as_ref()
            .is_some_and(|e| e.tokens == snap.tokens)
        {
            self.end_snap = None;
        }
        if keep_prompt {
            self.clear_keep_prompt();
        }
        let stamp = self.tick();
        self.user_snaps.push_back(UserEntry {
            snap,
            last_used: Cell::new(stamp),
            from_disk,
            keep_prompt,
        });
        self.enforce_limits();
    }

    pub(crate) fn mark_keep_by_tokens(&mut self, tokens: &[TokenId]) -> bool {
        let Some(pos) = self.user_snaps.iter().position(|e| e.snap.tokens == tokens) else {
            return false;
        };
        self.clear_keep_prompt();
        self.user_snaps[pos].keep_prompt = true;
        true
    }

    pub(crate) fn user_by_tokens(&self, tokens: &[TokenId]) -> Option<&Snapshot> {
        self.user_snaps
            .iter()
            .find(|e| e.snap.tokens == tokens)
            .map(|e| &e.snap)
    }

    pub(crate) fn is_from_disk(&self, index: usize) -> bool {
        index != END_SNAP_INDEX && self.user_snaps.get(index).is_some_and(|e| e.from_disk)
    }

    pub(crate) fn remove_snapshot(&mut self, index: usize) {
        if index == END_SNAP_INDEX {
            self.end_snap = None;
        } else if index < self.user_snaps.len() {
            self.user_snaps.remove(index);
        }
    }

    pub(crate) fn insert_end(&mut self, snap: Snapshot) {
        if snap.tokens.is_empty() || snap.state.len() > self.max_bytes {
            return;
        }
        self.user_snaps.retain(|e| e.snap.tokens != snap.tokens);
        self.end_snap = Some(snap);
        self.enforce_limits();
    }

    pub(crate) fn clear(&mut self) {
        self.user_snaps.clear();
        self.end_snap = None;
    }

    pub(crate) fn total_bytes(&self) -> usize {
        let user_bytes: usize = self.user_snaps.iter().map(|e| e.snap.state.len()).sum();
        let end_bytes = self.end_snap.as_ref().map_or(0, |e| e.state.len());
        user_bytes + end_bytes
    }

    #[cfg(test)]
    pub(crate) fn corrupt_all(&mut self) {
        for entry in &mut self.user_snaps {
            if let Some(first) = entry.snap.state.first_mut() {
                *first ^= 0xFF;
            }
            entry
                .snap
                .state
                .truncate(entry.snap.state.len().saturating_sub(1));
        }
        if let Some(end) = &mut self.end_snap {
            if let Some(first) = end.state.first_mut() {
                *first ^= 0xFF;
            }
            end.state.truncate(end.state.len().saturating_sub(1));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn snap(tokens: &[TokenId], state_len: usize) -> Snapshot {
        Snapshot {
            tokens: tokens.to_vec(),
            state: vec![1u8; state_len],
        }
    }

    #[test]
    fn live_prefix_is_reused() {
        let cache = PromptCache::new(1024);
        assert_eq!(
            cache.choose(&[1, 2, 3, 4], &[1, 2, 3]),
            Reuse::Live { keep: 3 }
        );
    }

    #[test]
    fn longest_snapshot_wins() {
        let mut cache = PromptCache::new(1024);
        cache.insert_user(snap(&[1, 2], 4));
        cache.insert_user(snap(&[1, 2, 3], 4));
        match cache.choose(&[1, 2, 3, 9], &[7]) {
            Reuse::Snapshot { index, keep } => {
                assert_eq!(keep, 3);
                assert_eq!(cache.snapshot(index).tokens, vec![1, 2, 3]);
            }
            other => panic!("expected Snapshot, got {other:?}"),
        }
    }

    #[test]
    fn reuse_leaves_at_least_one_token() {
        let mut cache = PromptCache::new(1024);
        cache.insert_user(snap(&[1, 2, 3], 4));
        assert_eq!(cache.choose(&[1, 2, 3], &[]), Reuse::None);
        assert_eq!(cache.choose(&[1, 2, 3], &[1, 2, 3]), Reuse::None);
    }

    #[test]
    fn different_start_is_a_miss() {
        let mut cache = PromptCache::new(1024);
        cache.insert_user(snap(&[1, 2, 3], 4));
        assert_eq!(cache.choose(&[9, 2, 3, 4], &[9, 2, 4]), Reuse::None);
    }

    #[test]
    fn live_beats_shorter_snapshot() {
        let mut cache = PromptCache::new(1024);
        cache.insert_user(snap(&[1, 2], 4));
        assert_eq!(
            cache.choose(&[1, 2, 3, 4, 5], &[1, 2, 3, 4]),
            Reuse::Live { keep: 4 }
        );
    }

    #[test]
    fn user_snapshots_capped_at_three() {
        let mut cache = PromptCache::new(1024);
        cache.insert_user(snap(&[1], 4));
        cache.insert_user(snap(&[2], 4));
        cache.insert_user(snap(&[3], 4));
        cache.insert_user(snap(&[4], 4));
        assert!(!cache.has(&[1]));
        assert!(cache.has(&[2]));
        assert!(cache.has(&[3]));
        assert!(cache.has(&[4]));
    }

    #[test]
    fn end_snapshot_keeps_latest() {
        let mut cache = PromptCache::new(1024);
        cache.insert_end(snap(&[1, 2], 4));
        cache.insert_end(snap(&[1, 2, 3], 4));
        assert!(!cache.has(&[1, 2]));
        assert!(cache.has(&[1, 2, 3]));
    }

    #[test]
    fn byte_cap_evicts_oldest() {
        let mut cache = PromptCache::new(10);
        cache.insert_user(snap(&[1], 6));
        cache.insert_user(snap(&[2], 6));
        assert!(!cache.has(&[1]));
        assert!(cache.has(&[2]));
        assert_eq!(cache.total_bytes(), 6);
    }

    #[test]
    fn oversized_snapshot_is_not_stored() {
        let mut cache = PromptCache::new(10);
        cache.insert_user(snap(&[1], 11));
        cache.insert_end(snap(&[2], 11));
        assert!(!cache.has(&[1]));
        assert!(!cache.has(&[2]));
        assert_eq!(cache.total_bytes(), 0);
    }

    #[test]
    fn recently_chosen_user_snapshot_is_kept_over_older_unused() {
        let mut cache = PromptCache::new(1024);
        cache.insert_user(snap(&[1], 4));
        cache.insert_user(snap(&[2], 4));
        cache.insert_user(snap(&[3], 4));
        // Touch [1] by choosing it.
        assert!(matches!(
            cache.choose(&[1, 99], &[]),
            Reuse::Snapshot { keep: 1, .. }
        ));
        // Adding [4] should evict [2], the least recently chosen or inserted.
        cache.insert_user(snap(&[4], 4));
        assert!(cache.has(&[1]));
        assert!(!cache.has(&[2]));
        assert!(cache.has(&[3]));
        assert!(cache.has(&[4]));
    }

    #[test]
    fn eviction_keeps_latest_keep_prompt_snapshot() {
        let mut cache = PromptCache::new(1024);
        cache.insert_user_with_keep(snap(&[1], 4), true);
        cache.insert_user_with_keep(snap(&[2], 4), false);
        cache.insert_user_with_keep(snap(&[3], 4), false);
        cache.insert_user_with_keep(snap(&[4], 4), false);
        assert!(cache.has(&[1]), "keep_prompt snapshot [1] must survive");
        assert!(
            !cache.has(&[2]),
            "oldest non-keep_prompt [2] must be evicted"
        );
        assert!(cache.has(&[3]));
        assert!(cache.has(&[4]));

        // A newer keep_prompt snapshot replaces protection from [1].
        cache.insert_user_with_keep(snap(&[5], 4), true);
        assert!(!cache.has(&[1]), "older keep_prompt [1] may now be evicted");
        assert!(cache.has(&[3]));
        assert!(cache.has(&[4]));
        assert!(cache.has(&[5]));
    }
}
