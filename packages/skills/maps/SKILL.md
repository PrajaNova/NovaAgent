---
name: Maps
description: Show a place, find places nearby, start directions or compare routes in Google Maps.
tools: maps, open_link, open_app
examples: point me to the closest pharmacy | guide me to central station on foot | compare bus and driving time to the airport | show the nearest bakery on the map | dirctions to the nearest hospital | navigat me to downtown by car | where is the closest gas station | how long to walk to the mall | fastest route home right now | transit options to city center | find an atm near me | open google maps for the museum
search: nearby pharmacy | closest atm | google maps pin | driving directions | walking route | cycling path | bus transit option | train commute | fastest route eta | petrol pump nearby | traffic time | map location
---
1. Place or address ("show me X"): call maps with action show and destination X.
2. Nearby ("petrol pump near me", "ATM"): call maps with action show and that word as the destination.
3. Directions: call maps with action show, the place and a mode (driving, walking, bicycling, transit). Default to driving.
4. Fastest route, how long, bus or train options: call maps with action routes. Report only the times and routes it returns.
5. If a place name is vague, ask once which one is meant. Never guess an address.
6. Starting directions does not mean the user has arrived. Say "Started directions to X".
Never tap Start on a trip the user did not ask for.
