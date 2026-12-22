use nova_types::ReplyStats;

pub fn format(stats: &ReplyStats) -> String {
    let unit = if stats.out_tokens == 1 {
        "token"
    } else {
        "tokens"
    };
    let total_ms = stats.total_ms();
    let secs = total_ms as f64 / 1000.0;
    let time = if total_ms < 10_000 {
        format!("{secs:.1} s")
    } else {
        format!("{secs:.0} s")
    };
    match stats.tokens_per_second() {
        Some(tps) => format!("{} {unit} · {tps:.1} tok/s · {time}", stats.out_tokens),
        None => format!("{} {unit} · {time}", stats.out_tokens),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use nova_types::GenStats;

    #[test]
    fn format_examples() {
        let mut s1 = ReplyStats::default();
        s1.add(GenStats {
            prompt_tokens: 100,
            reused_tokens: 50,
            prefill_ms: 8_300,
            out_tokens: 62,
            decode_ms: 4_100,
        });
        assert_eq!(format(&s1), "62 tokens · 15.1 tok/s · 12 s");

        let mut s2 = ReplyStats::default();
        s2.add(GenStats {
            prompt_tokens: 80,
            reused_tokens: 0,
            prefill_ms: 237,
            out_tokens: 24,
            decode_ms: 1_363,
        });
        assert_eq!(format(&s2), "24 tokens · 17.6 tok/s · 1.6 s");

        let mut s3 = ReplyStats::default();
        s3.add(GenStats {
            prompt_tokens: 10,
            reused_tokens: 0,
            prefill_ms: 100,
            out_tokens: 1,
            decode_ms: 100,
        });
        assert_eq!(format(&s3), "1 token · 10.0 tok/s · 0.2 s");
    }

    #[test]
    fn format_handles_zero() {
        let mut s = ReplyStats::default();
        s.add(GenStats {
            prompt_tokens: 10,
            reused_tokens: 0,
            prefill_ms: 200,
            out_tokens: 5,
            decode_ms: 0,
        });
        let text = format(&s);
        assert_eq!(text, "5 tokens · 0.2 s");
        assert!(!text.contains("inf") && !text.contains("NaN"));
        assert_eq!(s.tokens_per_second(), None);

        let zero_out = ReplyStats {
            rounds: 1,
            prompt_tokens: 10,
            reused_tokens: 0,
            out_tokens: 0,
            prefill_ms: 500,
            decode_ms: 100,
        };
        assert_eq!(zero_out.tokens_per_second(), None);
        assert_eq!(format(&zero_out), "0 tokens · 0.6 s");
    }
}
