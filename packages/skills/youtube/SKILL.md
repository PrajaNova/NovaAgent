---
name: YouTube
description: Search YouTube, list what's on screen, play, pause, resume or go back, or open a YouTube link.
tools: youtube, open_link
examples: search youtube for lofi study beats | play the second video on screen | read every youtube result visible | pause the video and go back | find guitar lessons on youtub | play result number three on youtube | resume the youtube clip | open https://youtu.be/abc123 | what yt videos are showing | pause youtube playback pls | search yt for pasta recipe | go back to youtube search results
search: youtube search | yt video clip | watch video tutorial | play video result | youtube results list | pause video clip | resume video playback | youtube back page | music video clip | channel playlist | youtub | open youtube url
---
1. For "search X", "find X" or "play X" (a song or video name), call youtube with action search, 2 to 5 search words in query, and index 1. Never use list for a search. Leave out "play" and "on YouTube".
2. Only for "what's on screen", "read the list" or "what videos are there", call youtube with action list, query "", and index 1.
3. When the user picks a number or title (now or in the next message), call youtube with action play, query "", and index set to the exact number the user said (play 2 means index 2, 1 is the first).
4. For "resume", "continue" or a bare "play" with no song, video name or number, call youtube with action resume, query "", and index 1.
5. For "pause" call youtube with action pause. For "go back" call youtube with action back. Use query "" and index 1 when not needed.
6. Reply with the tool's text exactly. Do not search again.
7. If the user gave a youtu.be or youtube.com link, call open_link with that exact link. Never open other sites.
8. If YouTube is missing or play fails, say so.
Never tap Subscribe, Join, Buy or a sign-in prompt.
