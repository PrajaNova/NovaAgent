/// Hides `<think>…</think>` (or dialect-specific reasoning / fake-result) blocks from a
/// streamed reply, with state across chunk boundaries.
const TOOL_CALL_OPEN: &str = "<tool_call>";

#[derive(Debug, Clone)]
pub struct ThinkFilter {
    open_tag: String,
    close_tag: String,
    release_unclosed: bool,
    buf: String,
    thinking: String,
    in_think: bool,
    trim_leading: bool,
    /// Some visible (non-blank) text has gone out.
    shown: bool,
    /// LFM3 with thinking off sometimes writes its answer, a stray `</think>`, then the answer
    /// again; its chat template keeps only the part after the tag. We already showed the first
    /// copy, so everything after such a tag is hidden (2026-12-23, doubled replies on the phone).
    done: bool,
    /// What came after that tag. A tool call in it is the model's real move (S22, 2026-12-24:
    /// "I don't have access…</think><tool_call>search_tools…"), so `flush` releases the call.
    tail: String,
}

impl Default for ThinkFilter {
    fn default() -> Self {
        Self::new("<think>", "</think>", true)
    }
}

impl ThinkFilter {
    pub fn new(
        open_tag: impl Into<String>,
        close_tag: impl Into<String>,
        release_unclosed: bool,
    ) -> Self {
        Self {
            open_tag: open_tag.into(),
            close_tag: close_tag.into(),
            release_unclosed,
            buf: String::new(),
            thinking: String::new(),
            in_think: false,
            trim_leading: false,
            shown: false,
            done: false,
            tail: String::new(),
        }
    }

    pub fn tool_responses() -> Self {
        Self::new("<tool_response>", "</tool_response>", false)
    }

    pub fn feed(&mut self, chunk: &str) -> String {
        if self.done {
            self.tail.push_str(chunk);
            return String::new();
        }
        self.buf.push_str(chunk);
        let mut out = String::new();
        loop {
            if self.in_think {
                let Some(end) = self.buf.find(&self.close_tag) else {
                    let keep = self.partial_suffix(&self.close_tag);
                    let cut = self.buf.len() - keep;
                    self.thinking.push_str(&self.buf[..cut]);
                    self.buf.drain(..cut);
                    break;
                };
                self.buf.drain(..end + self.close_tag.len());
                self.thinking.clear();
                self.in_think = false;
                self.trim_leading = true;
            } else {
                let open = self.buf.find(&self.open_tag);
                let stray = self.buf.find(&self.close_tag);
                match (stray, open) {
                    (Some(s), _) if open.is_none_or(|o| s < o) => {
                        let text = self.buf[..s].to_string();
                        self.visible(&mut out, &text);
                        self.buf.drain(..s + self.close_tag.len());
                        if self.close_tag == "</think>" && self.shown {
                            self.done = true;
                            self.tail = std::mem::take(&mut self.buf);
                            break;
                        }
                    }
                    (_, Some(o)) => {
                        let text = self.buf[..o].to_string();
                        self.visible(&mut out, &text);
                        self.buf.drain(..o + self.open_tag.len());
                        self.in_think = true;
                    }
                    _ => {
                        let keep = self
                            .partial_suffix(&self.open_tag)
                            .max(self.partial_suffix(&self.close_tag));
                        let cut = self.buf.len() - keep;
                        let text = self.buf[..cut].to_string();
                        self.visible(&mut out, &text);
                        self.buf.drain(..cut);
                        break;
                    }
                }
            }
        }
        out
    }

    pub fn flush(&mut self) -> String {
        if self.done {
            self.buf.clear();
            let tail = std::mem::take(&mut self.tail);
            return match tail.find(TOOL_CALL_OPEN) {
                Some(i) => tail[i..].to_string(),
                None => String::new(),
            };
        }
        let mut out = String::new();
        let buf = std::mem::take(&mut self.buf);
        let thinking = std::mem::take(&mut self.thinking);
        if self.in_think {
            self.trim_leading = true;
            if self.release_unclosed {
                let combined = format!("{thinking}{buf}");
                self.visible(&mut out, &combined);
            }
            self.in_think = false;
        } else {
            self.visible(&mut out, &buf);
        }
        out
    }

    fn visible(&mut self, out: &mut String, text: &str) {
        let t = if self.trim_leading {
            let trimmed = text.trim_start();
            if !trimmed.is_empty() {
                self.trim_leading = false;
            }
            trimmed
        } else {
            text
        };
        if !t.trim().is_empty() {
            self.shown = true;
        }
        out.push_str(t);
    }

    fn partial_suffix(&self, tag: &str) -> usize {
        let max_n = tag.len().saturating_sub(1).min(self.buf.len());
        for n in (1..=max_n).rev() {
            if tag.is_char_boundary(n) && self.buf.as_bytes().ends_with(&tag.as_bytes()[..n]) {
                return n;
            }
        }
        0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(chunks: &[&str]) -> Vec<String> {
        let mut f = ThinkFilter::default();
        let mut out: Vec<String> = chunks.iter().map(|c| f.feed(c)).collect();
        out.push(f.flush());
        out.into_iter().filter(|s| !s.is_empty()).collect()
    }

    #[test]
    fn plain_text_passes_through() {
        assert_eq!("Hello world", run(&["Hello", " world"]).concat());
    }

    #[test]
    fn drops_think_block_split_across_chunks_and_trims_whitespace_after_it() {
        assert_eq!(
            "Hello world",
            run(&["<thi", "nk>reason", "ing</th", "ink>\n\nHello", " world"]).concat()
        );
    }

    #[test]
    fn empty_think_prefix_leaves_only_the_answer() {
        assert_eq!(vec!["Hi"], run(&["<think>\n\n</think>\n\n", "Hi"]));
    }

    #[test]
    fn holds_back_a_partial_tag_prefix_and_releases_it_when_it_is_not_a_tag() {
        let mut f = ThinkFilter::default();
        assert_eq!("a ", f.feed("a <"));
        assert_eq!("<b", f.feed("b"));
        assert_eq!("x", f.feed("x<"));
        assert_eq!("<", f.flush());
    }

    #[test]
    fn an_unclosed_think_block_releases_its_text_at_flush() {
        assert_eq!(
            "Paris is the capital.",
            run(&["<think>\n", "Paris is ", "the capital."]).concat()
        );
    }

    #[test]
    fn a_stray_close_tag_before_any_text_is_dropped() {
        assert_eq!("Hi there", run(&["</think>Hi there"]).concat());
        assert_eq!("Hi there", run(&["  </th", "ink>Hi there"]).concat().trim());
    }

    #[test]
    fn the_repeat_after_a_stray_close_tag_is_hidden() {
        assert_eq!(
            "15% of 240 is 36.",
            run(&["15% of 240 is 36.</think>15% of 240 is 36."]).concat()
        );
        assert_eq!(
            "Torch is now off.",
            run(&[
                "Torch is now off.</th",
                "ink>Torch is now off. Anything else?"
            ])
            .concat()
        );
    }

    #[test]
    fn a_tool_call_after_a_stray_close_tag_is_kept() {
        let call = "<tool_call>\n{\"name\":\"search_tools\",\"arguments\":{\"query\":\"battery level\"}}\n</tool_call>";
        let out = run(&[
            "I don't have access to your battery level.</th",
            "ink><tool_",
            &call["<tool_".len()..],
        ]);
        assert_eq!(
            vec!["I don't have access to your battery level.", call],
            out
        );
        let out = run(&["Opening it now.</think>Opening it.", call]);
        assert_eq!(out.last().map(String::as_str), Some(call));
        assert!(!out.concat().contains("Opening it.<"));
    }

    #[test]
    fn a_think_block_mid_reply_is_dropped() {
        assert_eq!("A B", run(&["A <think>x</think>", "B"]).concat());
    }
}
