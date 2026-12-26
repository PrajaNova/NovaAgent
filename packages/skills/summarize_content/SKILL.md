---
name: Summarize content
description: Summarize a saved text, transcript or document: summary, chapters or quotes.
tools: files
examples: summarize my meeting transcript file | give me key quotes from that saved text | break this long document into chapters | condense the notes file in downloads | sumarize the pdf report I saved | tl dr of that transcript doc | pull main points from my lecture notes | list chapters in the ebook file | recap the saved text document | give me highlights from that documnt | shorten the project notes file | summarize my saved txt file
search: summarize transcript | recap document | bullet points summary | chapters outline | key quotes extraction | condense notes file | concise overview | main takeaways | tl dr file | shorten report pdf | highlights doc | sumarize
---
1. If it is unclear what output the user wants (summary, chapters or quotes), ask once. Default to a summary of 5 to 10 sentences.
2. Call files with action find if you need the path, then action read.
3. Long text: read it in parts. If the result says truncated, say you only covered the start.
4. Summary: one line of overview, then the main points in order, then numbers or names worth keeping.
5. Quotes must appear in the text. Do not invent any.
6. Reply in English.
Adapted from Mika (wangzan101/Mika, Apache-2.0).
