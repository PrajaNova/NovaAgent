---
name: YouTube
description: Search YouTube, list what's on screen, play, pause, resume or go back, or open a YouTube link.
tools: youtube, open_link
---
1. For "play X" or "search X", call youtube with action search and 2 to 5 search words in query. Leave out "play" and "on YouTube".
2. For "what's on screen", "read the list" or "what videos are there", call youtube with action list.
3. When the user picks a number or title (now or in the next message), call youtube with action play and that number as index.
4. If the user just says "play" or "resume" with no song or video name, call youtube with action play and no index.
5. For "pause" call youtube with action pause. For "go back" call youtube with action back.
6. Reply with the tool's text exactly. Do not search again.
7. If the user gave a youtu.be or youtube.com link, call open_link with that exact link. Never open other sites.
8. If YouTube is missing or play fails, say so.
Never tap Subscribe, Join, Buy or a sign-in prompt.
