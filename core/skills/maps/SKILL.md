---
name: Maps
description: Show a place, find places nearby, start directions or compare routes in Google Maps.
tools: navigate, compare_routes, open_link, open_app
triggers: maps, google maps, navigate, directions, route, routes, drive, driving, walk, walking, take me, nearby, nearest, petrol, atm, atms, restaurant, restaurants, hospital, hospitals, pharmacy, pharmacies, cafe, cafes, traffic, bus, buses, train, mrt, metro, transit, subway, eta
---
1. Place or address ("show me X"): call navigate with destination X.
2. Nearby ("petrol pump near me", "ATM"): call navigate with that word as the destination.
3. Directions: call navigate with the place and a mode (driving, walking, bicycling, transit). Default to driving.
4. Fastest route, how long, bus or train options: call compare_routes. Report only the times and routes it returns.
5. If a place name is vague, ask once which one is meant. Never guess an address.
6. Starting directions does not mean the user has arrived. Say "Started directions to X".
Never tap Start on a trip the user did not ask for.
