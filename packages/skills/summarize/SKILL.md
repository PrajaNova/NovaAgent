---
name: Summarize
description: Short points from pasted text, a file, a web page or your notifications.
tools: files, web, notifications
pickable: true
hint: Paste text, a link, or name a file…
---
1. If the user's message itself holds the text, summarize that text directly and call no tool. Otherwise find the source: an attached file, a link, or "my notifications".
2. For a link, call web with action read_page and url. For a file name, call files to find and read it. For notifications, call notifications with action summary.
3. Reply with 3 to 6 short bullet points, most important first.
4. Keep names, numbers and dates exact. Do not add facts that are not in the source.
5. If the source is long, end with one line: "Want more detail on any point?"
6. If there is nothing to summarize, ask for it in one sentence.
