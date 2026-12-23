//! Makes the tool-call grammar keep `enum` params to their listed values.
//!
//! llama.cpp builds the tool-call grammar from each tool's JSON schema, but for templates that
//! write string arguments as raw text it drops the schema of string params: Qwen3.5 and LFM3
//! (`<parameter=action>` … `</parameter>`) get `xml-arg-string`, any text up to the closing tag;
//! Gemma 4 (`action:<|"|>…<|"|>`) gets `gemma4-value`, any value at all. So `"enum"` never reaches
//! the sampler and small models invent values ("battery", "one", made-up skill ids).
//!
//! [`enforce_enums`] rewrites the GBNF text llama.cpp produced: for every string param with an
//! `enum`, the free-text rule is replaced by a choice of the listed values in the same format.
//! The parser is unchanged (it still reads the value as raw text up to the closing tag).

use serde_json::Value;

/// Tool name, param name, allowed values.
pub(crate) type ParamEnum = (String, String, Vec<String>);

const XML_TOOL_OPEN: &str = "(\"<function=\" \"";
const XML_ARG_OPEN: &str = "(\"<parameter=\" \"";
const XML_ARG_STRING: &str = "xml-arg-string";
const XML_ARG_CLOSE: &str = "\"\\n</parameter>\\n\"";
const GEMMA_VALUE: &str = "gemma4-value";
const GEMMA_STRING_RULE: &str = "gemma4-string";

/// The string enums of the tools the grammar is built from, as `nova_turn_begin` picks them:
/// only `callable_tools` when `call_only_callable` is set and they are not empty, else
/// `tools` then `callable_tools`. The first definition of a tool name wins.
pub(crate) fn enums_from_request(req: &Value) -> Vec<ParamEnum> {
    let list = |key: &str| -> Vec<Value> {
        req.get(key)
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default()
    };
    let callable = list("callable_tools");
    let only_callable = req
        .get("call_only_callable")
        .and_then(Value::as_bool)
        .unwrap_or(false)
        && !callable.is_empty();
    let tools: Vec<Value> = if only_callable {
        callable
    } else {
        list("tools").into_iter().chain(callable).collect()
    };
    let mut seen: Vec<&str> = Vec::new();
    let mut out = Vec::new();
    for tool in &tools {
        let Some(func) = tool.get("function") else {
            continue;
        };
        let Some(name) = func.get("name").and_then(Value::as_str) else {
            continue;
        };
        if seen.contains(&name) {
            continue;
        }
        seen.push(name);
        let Some(props) = func
            .get("parameters")
            .and_then(|p| p.get("properties"))
            .and_then(Value::as_object)
        else {
            continue;
        };
        for (param, schema) in props {
            let Some(values) = schema.get("enum").and_then(Value::as_array) else {
                continue;
            };
            let values: Vec<String> = values
                .iter()
                .filter_map(|v| v.as_str().map(str::to_string))
                .collect();
            if !values.is_empty() {
                out.push((name.to_string(), param.clone(), values));
            }
        }
    }
    out
}

/// What [`enforce_enums`] did.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct EnumRewrite {
    /// The new grammar, or `None` when nothing changed.
    pub grammar: Option<String>,
    /// Enum params the grammar now keeps to their values (rewritten, or already listed).
    pub enforced: usize,
    /// `tool.param` of the enum params still free: a grammar shape this pass does not know.
    pub missed: Vec<String>,
}

/// Rewrites `grammar` so that every param in `enums` only accepts its listed values.
/// An enum param counts as enforced when it was rewritten, or when the grammar already lists
/// every value as a JSON string (formats that keep the schema); every other one is `missed`.
pub(crate) fn enforce_enums(grammar: &str, enums: &[ParamEnum]) -> EnumRewrite {
    let mut done = vec![false; enums.len()];
    let grammar_text = rewrite(grammar, enums, &mut done);
    let mut enforced = 0;
    let mut missed = Vec::new();
    for ((tool, param, values), done) in enums.iter().zip(done) {
        let listed = !values.is_empty()
            && values
                .iter()
                .all(|v| grammar.contains(&format!("\"\\\"{}\\\"\"", escape(v))));
        if done || listed {
            enforced += 1;
        } else {
            missed.push(format!("{tool}.{param}"));
        }
    }
    EnumRewrite {
        grammar: grammar_text,
        enforced,
        missed,
    }
}

fn rewrite(grammar: &str, enums: &[ParamEnum], done: &mut [bool]) -> Option<String> {
    if enums.is_empty() || grammar.is_empty() {
        return None;
    }
    let lines: Vec<&str> = grammar.lines().collect();
    let rules: Vec<Option<(&str, &str)>> = lines.iter().map(|l| l.split_once(" ::= ")).collect();

    // Grammar rule (`tool-3`) -> tool name, from the rule that opens each tool call.
    let mut tool_rules: Vec<(&str, &str)> = Vec::new();
    for (rule, body) in rules.iter().flatten() {
        if let Some(name) = xml_tool_name(body).or_else(|| gemma_tool_name(rule, body)) {
            tool_rules.push((rule, name));
        }
    }
    let tool_of = |rule: &str| -> Option<&str> {
        tool_rules
            .iter()
            .find(|(r, _)| *r == rule)
            .map(|(_, name)| *name)
    };
    let enum_index = |tool: &str, param: &str| -> Option<usize> {
        enums.iter().position(|(t, p, _)| t == tool && p == param)
    };
    let gemma_quotes = rules
        .iter()
        .flatten()
        .find(|(rule, _)| *rule == GEMMA_STRING_RULE)
        .and_then(|(_, body)| gemma_quotes(body));

    let mut changed = false;
    let mut out: Vec<String> = Vec::with_capacity(lines.len());
    let mut added: Vec<String> = Vec::new();
    for (line, parsed) in lines.iter().zip(&rules) {
        let Some((rule, body)) = parsed else {
            out.push((*line).to_string());
            continue;
        };
        // Qwen3.5 / LFM3: tool-N-arg-M ::= ("<parameter=" "P" ">") xml-arg-string
        if let Some((tool_rule, _)) = rule.split_once("-arg-") {
            if let (Some(tool), Some(param)) = (tool_of(tool_rule), xml_arg_param(body)) {
                if let Some(i) = enum_index(tool, param) {
                    done[i] = true;
                    let values = &enums[i].2;
                    let head = &body[..body.len() - XML_ARG_STRING.len()];
                    out.push(format!(
                        "{rule} ::= {head}\"\\n\" {} {XML_ARG_CLOSE}",
                        alternatives(values)
                    ));
                    changed = true;
                    continue;
                }
            }
        }
        // Gemma 4: tool-N-args(-rest-K) ::= … (("P" ":") space gemma4-value) …
        if let (Some((open, close)), Some(tool_rule)) = (gemma_quotes, gemma_args_owner(rule)) {
            if let Some(tool) = tool_of(tool_rule) {
                let mut new_body = (*body).to_string();
                for (i, (t, param, values)) in enums.iter().enumerate() {
                    if t != tool {
                        continue;
                    }
                    let from = format!("((\"{}\" \":\") space {GEMMA_VALUE})", escape(param));
                    if !new_body.contains(&from) {
                        continue;
                    }
                    let enum_rule = format!("nova-enum-{tool_rule}-{}", rule_name(param));
                    let to = format!("((\"{}\" \":\") space {enum_rule})", escape(param));
                    new_body = new_body.replace(&from, &to);
                    done[i] = true;
                    if !added
                        .iter()
                        .any(|a| a.starts_with(&format!("{enum_rule} ::= ")))
                    {
                        added.push(format!(
                            "{enum_rule} ::= {open} {} {close}",
                            alternatives(values)
                        ));
                    }
                }
                if new_body != *body {
                    out.push(format!("{rule} ::= {new_body}"));
                    changed = true;
                    continue;
                }
            }
        }
        out.push((*line).to_string());
    }
    if !changed {
        return None;
    }
    out.extend(added);
    let mut text = out.join("\n");
    if grammar.ends_with('\n') {
        text.push('\n');
    }
    Some(text)
}

/// `("<function=" "NAME" ">") …` -> NAME
fn xml_tool_name(body: &str) -> Option<&str> {
    let rest = body.strip_prefix(XML_TOOL_OPEN)?;
    let (name, rest) = rest.split_once('"')?;
    rest.starts_with(" \">\")").then_some(name)
}

/// `tool-N ::= ("NAME") tool-N-args` -> NAME
fn gemma_tool_name<'a>(rule: &str, body: &'a str) -> Option<&'a str> {
    let rest = body.strip_prefix("(\"")?;
    let (name, rest) = rest.split_once('"')?;
    (rest == format!(") {rule}-args")).then_some(name)
}

/// `("<parameter=" "P" ">") xml-arg-string` -> P
fn xml_arg_param(body: &str) -> Option<&str> {
    let rest = body.strip_prefix(XML_ARG_OPEN)?;
    let (param, rest) = rest.split_once('"')?;
    (rest == format!(" \">\") {XML_ARG_STRING}")).then_some(param)
}

/// `tool-N-args` or `tool-N-args-rest-K` -> `tool-N`
fn gemma_args_owner(rule: &str) -> Option<&str> {
    let i = rule.find("-args")?;
    let tail = &rule[i + "-args".len()..];
    (tail.is_empty() || tail.starts_with('-')).then_some(&rule[..i])
}

/// `<[52]> until-34 <[52]>` -> (`<[52]>`, `<[52]>`)
fn gemma_quotes(body: &str) -> Option<(&str, &str)> {
    let parts: Vec<&str> = body.split(' ').collect();
    match parts.as_slice() {
        [open, mid, close] if mid.starts_with("until-") => Some((open, close)),
        _ => None,
    }
}

fn alternatives(values: &[String]) -> String {
    let alts: Vec<String> = values
        .iter()
        .map(|v| format!("\"{}\"", escape(v)))
        .collect();
    format!("({})", alts.join(" | "))
}

/// Escapes a GBNF string literal's content.
fn escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c => out.push(c),
        }
    }
    out
}

/// Same as llama.cpp's `gbnf_format_rule_name`: runs of other characters become one `-`.
fn rule_name(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut in_invalid = false;
    for c in s.chars() {
        if c.is_ascii_alphanumeric() || c == '-' {
            out.push(c);
            in_invalid = false;
        } else if !in_invalid {
            out.push('-');
            in_invalid = true;
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    /// From `nova_turn_grammar` for Qwen3.5-2B (LFM3 is the same apart from token ids).
    const QWEN_GRAMMAR: &str = r#"integer ::= ("-"? integral-part)
root ::= trigger
space ::= | " " | "\n"{1,2} [ \t]{0,20}
tool-0 ::= ("<function=" "set_timer" ">") "\n" (tool-0-arg-0 (tool-0-arg-1 | tool-0-arg-2)*) "</function>\n"
tool-0-arg-0 ::= ("<parameter=" "seconds" ">") "\n" integer "\n</parameter>\n"
tool-0-arg-1 ::= ("<parameter=" "unit" ">") xml-arg-string
tool-0-arg-2 ::= ("<parameter=" "label" ">") xml-arg-string
tool-1 ::= ("<function=" "phone_settings" ">") "\n" (tool-1-arg-0) "</function>\n"
tool-1-arg-0 ::= ("<parameter=" "action" ">") xml-arg-string
tool-calls-rest ::= "\n" (tool-0 | tool-1) <[248059]> space
trigger ::= | <[248058]> tool-calls-rest | !<[248058]> trigger
xml-arg-string ::= until-39
"#;

    /// From `nova_turn_grammar` for LFM3-1.7B-QAD-Q4_0, `set_timer` shown (unchanged dump).
    const LFM3_GRAMMAR: &str = r#"integer ::= ("-"? integral-part)
integral-part ::= [0] | [1-9] [0-9]{0,15}
json-array ::= "[" space ("]" | json-value (space "," space json-value)* space "]")
json-bool ::= "true" | "false"
json-null ::= "null"
json-number ::= "-"? ("0" | [1-9] [0-9]*) ("." [0-9]+)? (("e" | "E") [+-]? [0-9]+)?
json-object ::= "{" space ("}" | json-string space ":" space json-value (space "," space json-string space ":" space json-value)* space "}")
json-string ::= "\"" ( [^"\\] | "\\" ( ["\\/ bfnrt] | "u" [0-9a-fA-F]{4} ) )* "\""
json-value ::= json-object | json-array | json-string | json-number | json-bool | json-null
root ::= trigger
space ::= | " " | "\n"{1,2} [ \t]{0,20}
tool-0 ::= ("<function=" "set_timer" ">") "\n" (tool-0-arg-0 (tool-0-arg-1 | tool-0-arg-2)*) "</function>\n"
tool-0-arg-0 ::= ("<parameter=" "seconds" ">") "\n" integer "\n</parameter>\n"
tool-0-arg-1 ::= ("<parameter=" "unit" ">") xml-arg-string
tool-0-arg-2 ::= ("<parameter=" "label" ">") xml-arg-string
tool-calls-rest ::= "\n" (tool-0) <[125020]> space
trigger ::= | <[125019]> tool-calls-rest | !<[125019]> trigger
until-39 ::= [\n] until-39-01 | ([^\n] | <[125019-125020]>) until-39
until-39-01 ::= [\n] until-39-01 | [<] until-39-02 | ([^\n<] | <[125019-125020]>) until-39
until-39-02 ::= [\n] until-39-01 | [/] until-39-03 | ([^\n/] | <[125019-125020]>) until-39
until-39-03 ::= [\n] until-39-01 | [p] until-39-04 | ([^\np] | <[125019-125020]>) until-39
until-39-04 ::= [\n] until-39-01 | [a] until-39-05 | ([^\na] | <[125019-125020]>) until-39
until-39-05 ::= [\n] until-39-01 | [r] until-39-06 | ([^\nr] | <[125019-125020]>) until-39
until-39-06 ::= [\n] until-39-01 | [a] until-39-07 | ([^\na] | <[125019-125020]>) until-39
until-39-07 ::= [\n] until-39-01 | [m] until-39-08 | ([^\nm] | <[125019-125020]>) until-39
until-39-08 ::= [\n] until-39-01 | [e] until-39-09 | ([^\ne] | <[125019-125020]>) until-39
until-39-09 ::= [\n] until-39-01 | [t] until-39-10 | ([^\nt] | <[125019-125020]>) until-39
until-39-10 ::= [\n] until-39-01 | [e] until-39-11 | ([^\ne] | <[125019-125020]>) until-39
until-39-11 ::= [\n] until-39-01 | [r] until-39-12 | ([^\nr] | <[125019-125020]>) until-39
until-39-12 ::= [\n] until-39-01 | [>] until-39-13 | ([^\n>] | <[125019-125020]>) until-39
until-39-13 ::= [\n] | ([^\n] | <[125019-125020]>) until-39
xml-arg-string ::= until-39
"#;

    /// From `nova_turn_grammar` for gemma-4-E2B.
    const GEMMA_GRAMMAR: &str = r#"gemma4-string ::= <[52]> until-34 <[52]>
gemma4-value ::= gemma4-string | gemma4-dict | gemma4-array | gemma4-number | gemma4-bool | gemma4-null
root ::= trigger
tool-0 ::= ("set_timer") tool-0-args
tool-0-args ::= "{" space ((("label" ":") space gemma4-value) tool-0-args-rest-1 | (("seconds" ":") space gemma4-value) tool-0-args-rest-2) space "}"
tool-0-args-rest-1 ::= "," space (("seconds" ":") space gemma4-value) tool-0-args-rest-2
tool-0-args-rest-2 ::= ("," space (("unit" ":") space gemma4-value))?
tool-1 ::= ("phone_settings") tool-1-args
tool-1-args ::= "{" space (("action" ":") space gemma4-value) space "}"
until-34 ::= | !<[52]> until-34"#;

    fn enums() -> Vec<ParamEnum> {
        vec![
            (
                "set_timer".into(),
                "unit".into(),
                vec!["s".into(), "m".into()],
            ),
            (
                "phone_settings".into(),
                "action".into(),
                vec!["flashlight_on".into(), "wifi_settings".into()],
            ),
        ]
    }

    fn rule<'a>(grammar: &'a str, name: &str) -> &'a str {
        grammar
            .lines()
            .find_map(|l| l.strip_prefix(&format!("{name} ::= ")))
            .unwrap_or_else(|| panic!("no rule {name} in:\n{grammar}"))
    }

    #[test]
    fn xml_enum_params_accept_only_listed_values() {
        let out = enforce_enums(QWEN_GRAMMAR, &enums())
            .grammar
            .expect("grammar changed");
        assert_eq!(
            rule(&out, "tool-0-arg-1"),
            r#"("<parameter=" "unit" ">") "\n" ("s" | "m") "\n</parameter>\n""#
        );
        assert_eq!(
            rule(&out, "tool-1-arg-0"),
            r#"("<parameter=" "action" ">") "\n" ("flashlight_on" | "wifi_settings") "\n</parameter>\n""#
        );
    }

    #[test]
    fn xml_free_string_and_typed_params_are_kept() {
        let out = enforce_enums(QWEN_GRAMMAR, &enums())
            .grammar
            .expect("grammar changed");
        assert_eq!(
            rule(&out, "tool-0-arg-2"),
            r#"("<parameter=" "label" ">") xml-arg-string"#
        );
        assert_eq!(
            rule(&out, "tool-0-arg-0"),
            r#"("<parameter=" "seconds" ">") "\n" integer "\n</parameter>\n""#
        );
        assert_eq!(out.lines().count(), QWEN_GRAMMAR.lines().count());
        assert!(out.ends_with('\n'));
    }

    #[test]
    fn gemma_enum_params_accept_only_listed_quoted_values() {
        let out = enforce_enums(GEMMA_GRAMMAR, &enums())
            .grammar
            .expect("grammar changed");
        assert_eq!(
            rule(&out, "tool-0-args-rest-2"),
            r#"("," space (("unit" ":") space nova-enum-tool-0-unit))?"#
        );
        assert_eq!(
            rule(&out, "nova-enum-tool-0-unit"),
            r#"<[52]> ("s" | "m") <[52]>"#
        );
        assert_eq!(
            rule(&out, "tool-1-args"),
            r#""{" space (("action" ":") space nova-enum-tool-1-action) space "}""#
        );
        assert_eq!(
            rule(&out, "nova-enum-tool-1-action"),
            r#"<[52]> ("flashlight_on" | "wifi_settings") <[52]>"#
        );
        // label and seconds keep any value.
        assert!(rule(&out, "tool-0-args").contains(r#"(("label" ":") space gemma4-value)"#));
        assert!(
            rule(&out, "tool-0-args-rest-1").contains(r#"(("seconds" ":") space gemma4-value)"#)
        );
    }

    #[test]
    fn no_enums_or_unknown_shape_leaves_grammar_alone() {
        let none = enforce_enums(QWEN_GRAMMAR, &[]);
        assert_eq!(
            (none.grammar, none.enforced, none.missed.len()),
            (None, 0, 0)
        );
        let empty = enforce_enums("", &enums());
        assert_eq!(empty.grammar, None);
        assert_eq!(empty.enforced, 0);
        let other_tool = vec![("clock".into(), "action".into(), vec!["timer".into()])];
        let other = enforce_enums(QWEN_GRAMMAR, &other_tool);
        assert_eq!(other.grammar, None);
        assert_eq!(other.missed, vec!["clock.action"]);
    }

    #[test]
    fn lfm3_enum_params_accept_only_listed_values() {
        let e = vec![(
            "set_timer".to_string(),
            "unit".to_string(),
            vec!["s".to_string(), "m".to_string()],
        )];
        let out = enforce_enums(LFM3_GRAMMAR, &e);
        assert_eq!((out.enforced, out.missed.len()), (1, 0));
        let g = out.grammar.expect("grammar changed");
        assert_eq!(
            rule(&g, "tool-0-arg-1"),
            r#"("<parameter=" "unit" ">") "\n" ("s" | "m") "\n</parameter>\n""#
        );
        assert_eq!(
            rule(&g, "tool-0-arg-2"),
            r#"("<parameter=" "label" ">") xml-arg-string"#
        );
    }

    #[test]
    fn every_enum_param_is_counted() {
        let q = enforce_enums(QWEN_GRAMMAR, &enums());
        assert_eq!((q.enforced, q.missed.len()), (2, 0));
        let g = enforce_enums(GEMMA_GRAMMAR, &enums());
        assert_eq!((g.enforced, g.missed.len()), (2, 0));
    }

    #[test]
    fn renamed_rules_count_zero_so_the_warning_fires() {
        // A llama.cpp update that renames the free-text rules: nothing is rewritten.
        let xml = QWEN_GRAMMAR.replace("xml-arg-string", "xml-raw-value");
        let out = enforce_enums(&xml, &enums());
        assert_eq!(out.grammar, None);
        assert_eq!(out.enforced, 0);
        assert_eq!(out.missed, vec!["set_timer.unit", "phone_settings.action"]);
        // Gemma without its quote rule: the values can't be written, so nothing is rewritten.
        let gemma = GEMMA_GRAMMAR.replace("gemma4-string ::=", "gemma4-text ::=");
        let out = enforce_enums(&gemma, &enums());
        assert_eq!(out.grammar, None);
        assert_eq!(out.enforced, 0);
        assert_eq!(out.missed.len(), 2);
    }

    #[test]
    fn json_formats_that_list_values_count_as_enforced() {
        let json_style = r#"root ::= tool-0 | tool-1
tool-0 ::= "{" space "\"unit\"" space ":" space ("\"s\"" | "\"m\"") "}"
tool-1 ::= "{" space "\"action\"" space ":" space json-string "}""#;
        let out = enforce_enums(json_style, &enums());
        assert_eq!(out.grammar, None);
        assert_eq!(out.enforced, 1);
        assert_eq!(out.missed, vec!["phone_settings.action"]);
    }

    #[test]
    fn enum_values_are_escaped() {
        let e = vec![(
            "phone_settings".to_string(),
            "action".to_string(),
            vec![r#"say "hi"\now"#.to_string()],
        )];
        let out = enforce_enums(QWEN_GRAMMAR, &e)
            .grammar
            .expect("grammar changed");
        assert!(
            rule(&out, "tool-1-arg-0").contains(r#"("say \"hi\"\\now")"#),
            "{}",
            rule(&out, "tool-1-arg-0")
        );
    }

    #[test]
    fn enums_come_from_the_tools_the_grammar_uses() {
        let tool = |name: &str, values: Value| {
            json!({"type": "function", "function": {"name": name, "parameters": {
                "type": "object",
                "properties": {
                    "action": {"type": "string", "enum": values},
                    "text": {"type": "string"},
                    "seconds": {"type": "integer"}
                }
            }}})
        };
        let req = json!({
            "tools": [tool("phone_settings", json!(["wifi_on"]))],
            "callable_tools": [tool("skill_read", json!(["alpha"])), tool("phone_settings", json!(["other"]))]
        });
        assert_eq!(
            enums_from_request(&req),
            vec![
                (
                    "phone_settings".to_string(),
                    "action".to_string(),
                    vec!["wifi_on".to_string()]
                ),
                (
                    "skill_read".to_string(),
                    "action".to_string(),
                    vec!["alpha".to_string()]
                ),
            ]
        );
        let mut only = req.clone();
        only["call_only_callable"] = json!(true);
        assert_eq!(
            enums_from_request(&only),
            vec![
                (
                    "skill_read".to_string(),
                    "action".to_string(),
                    vec!["alpha".to_string()]
                ),
                (
                    "phone_settings".to_string(),
                    "action".to_string(),
                    vec!["other".to_string()]
                ),
            ]
        );
    }
}
