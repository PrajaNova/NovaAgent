---
name: YouTube
description: Search YouTube or play a video, song or channel in the YouTube app.
tools: open_link, open_app, media
apps: youtube
---
1. Pick 2 to 5 search words from the request. Leave out "on YouTube" and "play".
2. Call open_link with url https://www.youtube.com/results?search_query=WORDS . Write spaces as + (lofi+beats).
3. If the user gave a youtu.be or youtube.com link, open that exact link instead.
4. The results page opens in the YouTube app. Say "Opened YouTube results for WORDS". Do not say a video is playing.
5. To pause or resume what is already playing, call media (pause or play). Do not search again.
6. If the link is refused or YouTube is missing, say so. Never open other sites.
Never tap Subscribe, Join, Buy or a sign-in prompt.
