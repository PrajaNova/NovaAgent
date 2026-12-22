/// Incremental UTF-8 decoder that buffers split multi-byte sequences across token pieces.
#[derive(Default)]
pub(crate) struct Utf8Decoder {
    pending: Vec<u8>,
}

impl Utf8Decoder {
    pub(crate) fn push(&mut self, bytes: &[u8]) -> String {
        self.pending.extend_from_slice(bytes);
        self.drain(false)
    }

    pub(crate) fn finish(&mut self) -> String {
        self.drain(true)
    }

    fn drain(&mut self, finish: bool) -> String {
        let mut out = String::new();
        loop {
            match std::str::from_utf8(&self.pending) {
                Ok(s) => {
                    if !s.is_empty() {
                        out.push_str(s);
                    }
                    self.pending.clear();
                    break;
                }
                Err(e) => {
                    let valid = e.valid_up_to();
                    if valid > 0 {
                        // Safety: `from_utf8` guarantees `&self.pending[..valid]` is valid UTF-8.
                        out.push_str(std::str::from_utf8(&self.pending[..valid]).unwrap());
                        self.pending.drain(..valid);
                    }
                    match e.error_len() {
                        Some(bad_len) => {
                            out.push('\u{FFFD}');
                            self.pending.drain(..bad_len);
                        }
                        None => {
                            if finish && !self.pending.is_empty() {
                                out.push('\u{FFFD}');
                                self.pending.clear();
                            }
                            break;
                        }
                    }
                }
            }
        }
        out
    }
}

/// Holds back text suffixes that could still complete one of the configured stop strings.
pub(crate) struct StopFilter {
    stops: Vec<String>,
    pending: String,
    stopped: bool,
}

impl StopFilter {
    pub(crate) fn new(stops: Vec<String>) -> Self {
        Self {
            stops: stops.into_iter().filter(|s| !s.is_empty()).collect(),
            pending: String::new(),
            stopped: false,
        }
    }

    /// Feeds decoded UTF-8 text. Returns `(safe_to_emit, hit_stop)`.
    pub(crate) fn push(&mut self, text: &str) -> (String, bool) {
        if self.stopped || text.is_empty() {
            return (String::new(), self.stopped);
        }
        if self.stops.is_empty() {
            return (text.to_string(), false);
        }

        self.pending.push_str(text);

        if let Some(idx) = self
            .stops
            .iter()
            .filter_map(|stop| self.pending.find(stop.as_str()))
            .min()
        {
            let emit = self.pending[..idx].to_string();
            self.pending.clear();
            self.stopped = true;
            return (emit, true);
        }

        let hold = self.longest_prefix_suffix();
        let emit_len = self.pending.len() - hold;
        if emit_len == 0 {
            return (String::new(), false);
        }
        let emit = self.pending[..emit_len].to_string();
        self.pending.drain(..emit_len);
        (emit, false)
    }

    /// Flushes any buffered tail when generation ends naturally (not stopped or cancelled).
    pub(crate) fn finish(&mut self) -> String {
        if self.stopped {
            self.pending.clear();
            return String::new();
        }
        std::mem::take(&mut self.pending)
    }

    fn longest_prefix_suffix(&self) -> usize {
        let mut best = 0usize;
        for stop in &self.stops {
            let max_check = self.pending.len().min(stop.len().saturating_sub(1));
            if max_check <= best {
                continue;
            }
            let min_start = self.pending.len() - max_check;
            for (idx, _) in self.pending.char_indices() {
                if idx < min_start {
                    continue;
                }
                let suffix = &self.pending[idx..];
                if stop.starts_with(suffix) {
                    best = best.max(suffix.len());
                    break;
                }
            }
        }
        best
    }
}
