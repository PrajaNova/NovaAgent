---
name: Web
description: Quick live facts (news, weather, prices, scores) or reading a web page by URL.
tools: web
---
1. For live or recent info (news, weather, prices, scores) or "search", call web with action search and query (2 to 4 keywords).
2. To read a specific article or URL the user gave, call web with action read_page and url (full http or https URL).
3. Not for places or directions, nor facts you already know or arithmetic.
Example, user: what's the weather in Singapore -> call web with action=search and query=weather Singapore.
Answer from the returned text in 1 to 3 short sentences, and name the source URL for each fact.
