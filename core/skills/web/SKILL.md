---
name: Web
description: Search the web for live information or fetch and read a web page by URL.
tools: web_search, fetch_page
triggers: search, google, look up, web, news, weather, price, prices, score, scores, fetch, http, https, www, webpage, webpages, web page, article, articles, url, urls, link, links, website, websites
---
1. For live or recent info (news, weather, prices, scores) or "search", call web_search with query (2 to 4 keywords).
2. To read a specific article or URL the user gave, call fetch_page with url (full http or https URL).
3. Not for places or directions, nor facts you already know or arithmetic.
Example, user: what's the weather in Singapore -> call web_search with query=weather Singapore.
Answer from the returned text in 1 to 3 short sentences, and name the source URL for each fact.
