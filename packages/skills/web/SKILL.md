---
name: Web
description: Quick live facts (news, weather, prices, scores) or reading a web page by URL.
tools: web
examples: look up the latest cricket score | read the article at https://example.com/story | check live forecast for tokyo | search current gold price online | weathr in madrid right now | google latest stock market news | serach exchange rate euro to yen | read this webpage https://example.org/news | any breaking headlines today | check live football match result | fetch text from https://example.net/blog | search online for train strike news
search: live weather | rain forecast | breaking news | stock price | gold rate | exchange rate | sports score | match standings | google lookup | internet search | fetch webpage text | read url article | wether | serach
---
1. For live or recent info (news, weather, prices, scores) or "search", call web with action search and query (2 to 4 keywords).
2. To read a specific article or URL the user gave, call web with action read_page and url (full http or https URL).
3. Not for places or directions, nor facts you already know or arithmetic.
Example, user: what's the weather in Singapore -> call web with action=search and query=weather Singapore.
Answer from the returned text in 1 to 3 short sentences, and name the source URL for each fact.
