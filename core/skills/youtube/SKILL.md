---
name: YouTube
description: Search YouTube or play a video, song or channel in the YouTube app.
tools: open_link, open_app, media, use_app
triggers: youtube, you tube, video, videos, watch, watching
---
1. Pick 2 to 5 search words from the request. Leave out "on YouTube" and "play".
2. Call open_link with url https://www.youtube.com/results?search_query=WORDS . Write spaces as + (lofi+beats).
3. If the user gave a youtu.be or youtube.com link, open that exact link instead.
4. The results page opens in the YouTube app. If the user did not ask to play, say "Opened YouTube results for WORDS" and stop.
5. If the user asked to play (play, play the first, play it), next call use_app with app youtube and task "tap the first video in the search results". Say it is playing only if use_app says it worked.
6. To pause or resume what is already playing, call media (pause or play). Do not search again.
7. If the link is refused or YouTube is missing, say so. Never open other sites.
Never tap Subscribe, Join, Buy or a sign-in prompt.
