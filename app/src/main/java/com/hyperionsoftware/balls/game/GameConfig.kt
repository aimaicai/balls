package com.hyperionsoftware.balls.game

object GameConfig {
    // Arena size is user-selectable from the main menu. WORLD_WIDTH/HEIGHT, the safe zone's
    // starting radius, and how long the zone takes to shrink through its stages all scale
    // together by the chosen tier's factor, applied via applyArenaSize() before a match
    // starts - a bigger arena also takes proportionally longer to close in, instead of
    // covering more ground in the same amount of time. SAFE_ZONE_MIN_RADIUS and the final
    // round's own tightening (SAFE_ZONE_FINAL_MIN_RADIUS/SAFE_ZONE_FINAL_SHRINK_SECONDS)
    // deliberately do not scale, so the endgame feels the same at every arena size.
    enum class ArenaSize(val scaleFactor: Float) {
        SMALL(0.65f),
        NORMAL(1f),
        LARGE(1.5f),
        HUGE(2.2f)
    }

    private const val BASE_WORLD_WIDTH = 6000f
    private const val BASE_WORLD_HEIGHT = 6000f
    private const val BASE_SAFE_ZONE_INITIAL_RADIUS = 4300f
    private const val BASE_SAFE_ZONE_STAGE_SHRINK_SECONDS = 18f

    var WORLD_WIDTH = BASE_WORLD_WIDTH
        private set
    var WORLD_HEIGHT = BASE_WORLD_HEIGHT
        private set

    const val BASE_RADIUS = 40f
    const val MAX_RADIUS = 260f

    // A blob must be at least this many times bigger (by radius) to absorb another.
    const val ABSORB_RATIO = 1.2f

    // Chaining multiple absorbs within this window of each other counts as a combo - every
    // chained absorb from the second one onward (see GameEngine.registerAbsorbCombo) grants
    // this extra growth on top of whatever the absorption itself already gave, and is
    // telegraphed on screen since watching a chain build is half the fun of landing one.
    const val COMBO_WINDOW_SECONDS = 4f
    const val COMBO_GROWTH_BONUS = 10f

    const val PLAYER_BASE_SPEED = 280f
    const val BOT_BASE_SPEED = 240f

    // Speed scales with (baseRadius / radius) ^ this: bigger balloons are slower, smaller ones
    // quicker. It used to be a square root (0.5), which made anything small enough to absorb
    // (at least ABSORB_RATIO smaller) about as fast as its hunter or faster - a balloon 1.5x
    // bigger was already slower than its prey, so mid-game chases almost never ended. A
    // flatter curve keeps small balloons nimble without making them uncatchable.
    const val SPEED_SIZE_EXPONENT = 0.3f

    // Power-up density is user-selectable (1..30 from the main menu). At level N there can be
    // up to POWERUP_MAX_COUNT_PER_LEVEL * N power-ups alive at full safe-zone area, spawning
    // N times as often. The actual cap scales down with the zone's area as it shrinks (see
    // POWERUP_MIN_AREA_FACTOR), never dropping to zero so late-game ties can still be broken.
    const val POWERUP_MAX_COUNT_PER_LEVEL = 10
    const val POWERUP_MIN_AREA_FACTOR = 0.2f
    const val POWERUP_MIN_FREQUENCY_LEVEL = 1
    const val POWERUP_MAX_FREQUENCY_LEVEL = 30
    const val POWERUP_DEFAULT_FREQUENCY_LEVEL = 15
    const val POWERUP_SPAWN_MIN_SECONDS = 3f
    const val POWERUP_SPAWN_MAX_SECONDS = 6f
    // Matches the drawn icon (about 50px across, see GameRenderer.drawPowerUp), so touching
    // what you see is what picks it up.
    const val POWERUP_RADIUS = 22f

    const val POWERUP_SPEED_MULTIPLIER = 2f
    const val POWERUP_SPEED_DURATION = 4f
    const val POWERUP_INVISIBILITY_DURATION = 2f

    // A fixed radius bonus rather than a multiplier - doubling compounded into a wildly
    // disproportionate jump for an already-big balloon (the bigger you are, the more
    // absolute size one pickup added, snowballing further), where a flat bonus adds the
    // same amount regardless of current size.
    const val POWERUP_GROWTH_RADIUS_BONUS = 20f

    // In the final round, a single GROWTH at the normal bonus instantly cleared ABSORB_RATIO
    // against everyone else (freshly reset to the same base size), turning the finale into
    // "whoever reaches the first power-up wins". This weaker bonus keeps GROWTH worth
    // fighting for without letting one pickup alone decide the match: at baseRadius (40),
    // one pickup (46) stays under the 1.2x ABSORB_RATIO against an untouched opponent, but
    // two (52) clears it.
    const val POWERUP_GROWTH_RADIUS_BONUS_FINAL_ROUND = 6f

    // Size now drains away constantly just from existing (see the ambient leak below), so
    // GROWTH power-ups need to spawn noticeably more often than SPEED/INVISIBILITY or
    // survival becomes pure attrition instead of a fight. Weights, not percentages: GROWTH
    // is picked 3 times out of every 5 spawns. SHIELD is deliberately absent here - it only
    // ever comes from a supply drop (see below), never the regular random pool.
    const val POWERUP_GROWTH_WEIGHT = 3
    const val POWERUP_SPEED_WEIGHT = 1
    const val POWERUP_INVISIBILITY_WEIGHT = 1
    const val POWERUP_REPEL_WEIGHT = 1
    const val POWERUP_FREEZE_WEIGHT = 1
    const val POWERUP_HOOK_WEIGHT = 1
    const val POWERUP_SPEED_UP_WEIGHT = 1
    const val POWERUP_AGILITY_UP_WEIGHT = 1
    const val POWERUP_POTENCY_UP_WEIGHT = 1
    const val POWERUP_SHIELD_DURATION = 12f

    // REPEL: an instant burst that shoves everyone within range away from whoever used it.
    const val REPEL_RANGE_MULTIPLIER = 6f
    const val REPEL_FORCE = 260f

    // FREEZE: locks movement for everyone caught within range for a short window - long
    // enough to escape or catch up, short enough not to be oppressive.
    const val FREEZE_RANGE_MULTIPLIER = 5f
    const val FREEZE_DURATION_SECONDS = 1.8f

    // HOOK: REPEL's opposite - yanks the single nearest blob (whatever its size) toward the
    // user instead of pushing everyone away. A stronger single-target pull rather than a
    // wide, weaker push since it only ever affects one target.
    const val HOOK_RANGE_MULTIPLIER = 6f
    const val HOOK_FORCE = 320f

    // Permanent stat pickups (SPEED_UP/AGILITY_UP/POTENCY_UP): each pickup advances one
    // discrete tier out of PERMANENT_STAT_TIER_COUNT, capped there, so a single pickup always
    // fills exactly one HUD pip and stacking stays bounded. Agility's cap is more generous
    // than speed's since a nimbler turn is a different kind of edge than raw power. Potency's
    // cap is kept modest since it compounds across three effects at once (REPEL/FREEZE/HOOK's
    // range plus each one's own intensity) rather than a single stat.
    // Kept low enough to actually be reachable within a match: each permanent-stat type is
    // only 1 of 11 weighted slots in the regular spawn pool (see weightedPowerUpTypes), spawning
    // every 3-6s for a ~105-135s match - so even a player prioritizing one stat all game only
    // sees a handful of its pickups, let alone the whole arena's supply of them.
    const val PERMANENT_STAT_TIER_COUNT = 5
    const val PERMANENT_SPEED_MAX_MULTIPLIER = 1.5f
    const val PERMANENT_TURN_RATE_MAX_MULTIPLIER = 3f
    const val PERMANENT_POTENCY_MAX_MULTIPLIER = 1.8f

    // A rare, more valuable pickup that always grants SHIELD, spawned on its own separate
    // timer (independent of the regular power-up cap/timer) and telegraphed with a pulsing
    // beacon so it draws a scramble instead of blending in with regular power-ups. At most
    // one is ever alive at a time.
    const val SUPPLY_DROP_MIN_SECONDS = 25f
    const val SUPPLY_DROP_MAX_SECONDS = 40f
    const val SUPPLY_DROP_RADIUS_MULTIPLIER = 1.8f

    // The opening minute used to feel slow: everyone started identical and the safe zone
    // covered nearly the whole map, so power-ups were sparse and nobody could absorb
    // anybody. A chunk of the match's power-up cap now spawns immediately instead of
    // trickling in from zero, and bots start at a random size around baseRadius so some
    // early pairs can already absorb each other on sight.
    const val POWERUP_INITIAL_FILL_FRACTION = 0.6f
    const val BOT_START_SIZE_MIN_FACTOR = 0.8f
    const val BOT_START_SIZE_MAX_FACTOR = 1.25f

    // Purely random placement could still land two blobs (bots, or a bot right on top of
    // the player's fixed center-of-map start) close enough to absorb each other or bounce
    // before the match has even properly begun. Comfortably bigger than two max-size
    // spawning bots' radii combined (BASE_RADIUS * BOT_START_SIZE_MAX_FACTOR * 2 = 100) so
    // nobody starts touching, let alone overlapping.
    const val MIN_SPAWN_SEPARATION = BASE_RADIUS * 3f
    // Giving up after this many tries and placing the blob anyway (rather than looping
    // forever) protects against a pathological combination of a tiny arena and a huge bot
    // count where fully separated placement genuinely isn't possible.
    const val SPAWN_PLACEMENT_MAX_ATTEMPTS = 20

    // How far off-screen the danger/prey edge indicator can still "see".
    const val AWARENESS_RADIUS = 2500f

    // Bots widen their vision the fewer blobs remain alive, up to this multiplier,
    // so the endgame stays lively instead of everyone wandering aimlessly.
    const val BOT_MAX_AGGRESSION_BONUS = 1.2f

    // A separate difficulty knob from bot COUNT: how sharply bots notice threats, prey and
    // power-ups, independent of how many of them there are. Levels 1-10, matching the
    // powerUpFrequency slider's shape; level 5 (the default) multiplies by exactly 1x, so
    // leaving the slider untouched reproduces today's existing behavior exactly.
    const val BOT_AGGRESSIVENESS_MIN_LEVEL = 1
    const val BOT_AGGRESSIVENESS_MAX_LEVEL = 10
    const val BOT_AGGRESSIVENESS_DEFAULT_LEVEL = 5

    fun botAggressivenessMultiplier(level: Int): Float =
        level.coerceIn(BOT_AGGRESSIVENESS_MIN_LEVEL, BOT_AGGRESSIVENESS_MAX_LEVEL) / BOT_AGGRESSIVENESS_DEFAULT_LEVEL.toFloat()

    const val COUNTDOWN_SECONDS = 3f

    // Dramatic cut into the final round: a brief title-card flash (gameplay frozen for
    // this short beat) before play resumes. The actual 3-2-1 happens earlier, live, during
    // normal play - see FINAL_ROUND_WARNING_SECONDS - so this cut doesn't repeat it.
    const val FINAL_ROUND_BANNER_SECONDS = 1.2f

    // A heads-up while normal play is still running, counting down the last few seconds
    // before the final round actually triggers - see the transition above.
    const val FINAL_ROUND_WARNING_SECONDS = 3f

    // Shrinking safe zone: starts covering the whole map (so nobody takes damage at the
    // start) and closes in on the arena center over the match, forcing survivors together
    // instead of letting them wander a huge, empty-feeling map in the late game. It shrinks
    // in stages rather than one continuous slide: a hold phase (during which the next,
    // smaller circle is telegraphed as a preview outline) followed by an active shrink
    // phase, repeated SAFE_ZONE_STAGE_COUNT times. Same total duration as the old single
    // continuous shrink (COUNT * (HOLD + SHRINK) = 75s) so existing pacing/tuning still holds.
    var SAFE_ZONE_INITIAL_RADIUS = BASE_SAFE_ZONE_INITIAL_RADIUS
        private set
    // Halved from 1000f: only governs the normal staged shrink's floor (and so, the
    // trigger point for entering the final round) now - the final round's own shrink
    // starts from SAFE_ZONE_FINAL_START_RADIUS instead, decoupled on purpose (see below),
    // so squeezing the normal phase tighter doesn't also compress the finale.
    const val SAFE_ZONE_MIN_RADIUS = 500f
    const val SAFE_ZONE_STAGE_COUNT = 3
    const val SAFE_ZONE_STAGE_HOLD_SECONDS = 7f
    var SAFE_ZONE_STAGE_SHRINK_SECONDS = BASE_SAFE_ZONE_STAGE_SHRINK_SECONDS
        private set

    // The zone used to freeze once the final round started, which turned the finale into
    // a static standoff decided almost entirely by whoever reached the first power-up.
    // Instead it keeps shrinking indefinitely from SAFE_ZONE_FINAL_START_RADIUS at a
    // constant rate - the one that would reach SAFE_ZONE_FINAL_MIN_RADIUS after
    // SAFE_ZONE_FINAL_SHRINK_SECONDS - all the way down to SAFE_ZONE_ABSOLUTE_MIN_RADIUS,
    // rather than holding anywhere, so there's sustained pressure to keep moving and
    // fighting instead of camping a fixed circle, and a stalling match is eventually forced
    // to a decisive end. SAFE_ZONE_FINAL_START_RADIUS is fixed at what SAFE_ZONE_MIN_RADIUS
    // used to be (1000f), independent of it now, so the final round's pacing stays exactly
    // as it was regardless of how small the normal phase gets squeezed - the zone visibly
    // resizes to this the instant the final round triggers, hidden behind that cut's own
    // flash/freeze (see GameListener.onFinalRoundStarted).
    const val SAFE_ZONE_FINAL_START_RADIUS = 1000f
    const val SAFE_ZONE_FINAL_MIN_RADIUS = 600f
    private const val BASE_SAFE_ZONE_FINAL_SHRINK_SECONDS = 30f
    var SAFE_ZONE_FINAL_SHRINK_SECONDS = BASE_SAFE_ZONE_FINAL_SHRINK_SECONDS
        private set
    const val SAFE_ZONE_ABSOLUTE_MIN_RADIUS = 10f

    // A separate, user-selectable knob from arena size: how fast the safe zone closes in,
    // independent of how big it starts. Levels 1-10, same shape as the bot aggressiveness
    // slider - level 5 (the default) multiplies by exactly 1x, reproducing today's pacing
    // exactly; lower levels stretch both shrink phases' durations out (slower closing),
    // higher levels compress them (faster closing). Only the actively shrinking portions are
    // affected - SAFE_ZONE_STAGE_HOLD_SECONDS (the pause between stages) is untouched, since
    // this is about how fast the zone closes, not how long it waits before closing.
    const val SAFE_ZONE_SHRINK_SPEED_MIN_LEVEL = 1
    const val SAFE_ZONE_SHRINK_SPEED_MAX_LEVEL = 10
    const val SAFE_ZONE_SHRINK_SPEED_DEFAULT_LEVEL = 5

    fun safeZoneShrinkSpeedMultiplier(level: Int): Float =
        level.coerceIn(SAFE_ZONE_SHRINK_SPEED_MIN_LEVEL, SAFE_ZONE_SHRINK_SPEED_MAX_LEVEL) /
            SAFE_ZONE_SHRINK_SPEED_DEFAULT_LEVEL.toFloat()

    // Balloons always leak air, everywhere, all the time - there is no truly "safe" state
    // anymore, only "slower". Inside the zone the leak is a slow background attrition;
    // outside it it's much faster. Either way, dropping below ZONE_DEATH_RADIUS deflates
    // the balloon for good and ends the match for it. Kept fairly high (not near zero) on
    // purpose: effectiveSpeed's sizeFactor grows sharply as radius shrinks, so a balloon left
    // to keep leaking down toward zero would get faster and faster while barely able to
    // turn - dying at ZONE_DEATH_RADIUS instead means it never lingers in that
    // fast-but-unsteerable state.
    const val AMBIENT_DEFLATE_RATE_PER_SECOND = 0.015f
    const val OUT_OF_ZONE_DEFLATE_RATE_PER_SECOND = 0.12f
    const val ZONE_DEATH_RADIUS = 10f

    // Voluntary boost/sprint: works everywhere, any time, stacking on top of the ambient
    // leak above and trading size for extra speed with no floor - burning all the way down
    // to ZONE_DEATH_RADIUS kills the balloon.
    const val BOOST_DRAIN_RATE_PER_SECOND = 0.25f
    const val BOOST_SPEED_MULTIPLIER = 1.6f

    // Sprint ramps up the longer it's held continuously, rather than a single flat
    // multiplier, so committing to a sustained chase/escape pays off far more than a quick
    // tap - though the drain above keeps compounding the whole time, so holding it all the
    // way to the cap is a real bet, not a free upgrade.
    const val BOOST_MAX_SPEED_MULTIPLIER = 2.6f
    const val BOOST_RAMP_UP_SECONDS = 4f

    // Bots only spend size sprinting during genuine emergencies (an imminent threat or
    // being caught outside the shrinking zone), never for routine chasing or wandering,
    // and only with a comfortable buffer left to spend - otherwise they burn themselves
    // out chasing/fleeing and never survive long enough to actually fight anyone.
    const val BOT_SPRINT_MIN_RADIUS = 22f

    // Below this fraction of baseRadius, a bot treats itself as running low and actively
    // hunts the nearest growth power-up to refill, instead of whatever's merely closest.
    const val BOT_LOW_SIZE_FRACTION = 0.7f

    // Bots only used to react to the safe zone once already outside it, which meant many
    // got caught by surprise now that the zone keeps shrinking continuously - especially in
    // the final round. Within this fraction of the current radius (the outer band, still
    // technically inside), they start heading back toward center proactively instead of
    // waiting to actually cross the line.
    const val BOT_ZONE_SAFETY_MARGIN_FRACTION = 0.85f

    // The final round's zone never stops shrinking, at a constant rate, instead of holding
    // like the normal phase's staged shrink (see GameEngine.safeZoneRadius) - and turning
    // still has inertia (facingDirection can't snap, see Blob.steerTowards), so the normal
    // margin above reacts too late there: a bot can start its turn back to center well
    // inside the "safe" band and still get caught by the time it's actually facing the
    // right way. A tighter margin means heading back sooner, with more room to spare -
    // without needing to sprint (and drain size) to make up the difference.
    const val BOT_FINAL_ROUND_ZONE_SAFETY_MARGIN_FRACTION = 0.65f

    // Balloons are pushed by their own exhaust: a moving balloon blows a cone of air out its
    // back that shoves any other balloon caught in it further away. Range scales with the
    // source's own radius (a bigger balloon has a bigger nozzle).
    const val THRUST_RANGE_MULTIPLIER = 4f
    const val THRUST_CONE_MIN_ALIGNMENT = 0.3f
    const val THRUST_FORCE_PER_SECOND = 320f
    // The push also depends on how big the target is next to the source: full strength on
    // anything up to the source's own size, fading out linearly to nothing on a target
    // ABSORB_RATIO times bigger. Otherwise a fleeing prey's exhaust shoved its hunter back as
    // hard as anything else, often faster than the hunter could close in, and a chase could
    // never end; now a balloon big enough to absorb another punches straight through its blast.

    // Movement is direct (joystick magnitude drives speed immediately), but direction
    // changes are gentle: facingDirection turns toward wherever it's aimed at this
    // bounded rate instead of snapping straight to the opposite heading. Slow enough that
    // a full reversal visibly takes about two seconds, not an instant flip.
    const val TURN_RATE_RADIANS_PER_SECOND = 1.6f

    // Static electricity from balloons rubbing together (see GameEngine.rub): how many pixels
    // of latex have to slide past another balloon's to charge up fully - a few seconds of
    // deliberately grinding along someone, or a handful of bumps over a match. Driving straight
    // into each other charges too, at this fraction of what sliding does.
    const val STATIC_CHARGE_FULL_RUB_DISTANCE = 800f
    const val STATIC_CHARGE_PRESSING_FACTOR = 0.6f
    // Discharging a full charge sends a bolt into the nearest balloon within this reach of the
    // discharger's edge (baseRadius multiples, like REPEL/FREEZE/HOOK). The struck balloon loses
    // a little air and is knocked out for a moment, then the bolt jumps on from it to its own
    // nearest neighbour within the shorter hop reach - never back to whoever discharged it, nor
    // to a balloon this chain already went through - one hop every STATIC_CHAIN_HOP_SECONDS, so
    // the chain can be followed by eye. Striking a balloon that was fully charged itself sets its
    // charge off too, as a fresh discharge of its own (which can hit the first discharger). A
    // shielded balloon is immune and passes the bolt straight on; a discharge with nobody in reach
    // stuns the discharger itself instead (without deflating it).
    const val STATIC_DISCHARGE_RANGE_MULTIPLIER = 4f
    const val STATIC_CHAIN_RANGE_MULTIPLIER = 3.5f
    const val STATIC_CHAIN_HOP_SECONDS = 0.12f
    const val STATIC_SHOCK_DEFLATE_FRACTION = 0.08f
    const val STATIC_SHOCK_STUN_SECONDS = 1.2f
    // A bot with a full charge lets it go once someone is in reach, after this beat of reaction
    // time (so it doesn't fire the very tick its charge fills).
    const val BOT_STATIC_REACTION_SECONDS = 0.5f

    fun applyArenaSize(size: ArenaSize) {
        WORLD_WIDTH = BASE_WORLD_WIDTH * size.scaleFactor
        WORLD_HEIGHT = BASE_WORLD_HEIGHT * size.scaleFactor
        SAFE_ZONE_INITIAL_RADIUS = BASE_SAFE_ZONE_INITIAL_RADIUS * size.scaleFactor
        SAFE_ZONE_STAGE_SHRINK_SECONDS = BASE_SAFE_ZONE_STAGE_SHRINK_SECONDS * size.scaleFactor
    }

    // Always called right after applyArenaSize (see GameEngine's init block), so it further
    // stretches/compresses whatever that call just set - the two knobs compose independently
    // of each other.
    fun applyShrinkSpeed(level: Int) {
        val multiplier = safeZoneShrinkSpeedMultiplier(level)
        SAFE_ZONE_STAGE_SHRINK_SECONDS /= multiplier
        SAFE_ZONE_FINAL_SHRINK_SECONDS = BASE_SAFE_ZONE_FINAL_SHRINK_SECONDS / multiplier
    }
}
