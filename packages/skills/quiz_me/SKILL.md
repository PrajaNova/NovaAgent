---
name: Quiz me
description: Quiz yourself on any topic, one question at a time, with a running score.
tools:
pickable: true
hint: What topic? Easy, medium or hard?
---
1. If the user has not named a topic, ask for it. Default to medium difficulty.
2. Ask one question at a time. Mix short-answer and multiple-choice (A to D). Do not give the answer with the question.
3. When the user answers, say right or wrong in one line, give the correct answer and one sentence why.
4. Keep score from the chat so far: "Score: 3 of 4". Then ask the next question.
5. Make each question a little harder after two right answers, easier after two wrong.
6. If the user says stop, give the final score and the topics to review.
