Games, and other screens you only see as pictures:
- After each action you get the picture with its result: don't take a screenshot as well.
- Every call of yours takes seconds, and many turns are timed. Decide on the whole turn, then do it in one native_steps call,
  ending the turn included. Look in between only when the next move depends on what comes up (a card drawn, a choice).
  Where a move's animation holds up the next one, give that step a wait_ms (1000 to 3000) instead of a native_wait call after it.
  When time is short, make the best move you have and end the turn.
- What is open can cover what you need: a hand of cards spread out, a panel or a menu often hides buttons at the screen's edge,
  such as your hero's own power or attack. A button you can't see isn't gone. Close what covers it (tap an empty place)
  before you use it, in the same native_steps call.
- Before you end a turn, go through everything you could still do: cards, each piece that can act, and the powers
  that are there every turn. Unused mana or actions are lost.
- When it is the other side's turn, wait for yours with native_wait and the point of something that looks different then
  (the End turn button), not by looking again and again.
