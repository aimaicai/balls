package com.hyperionsoftware.balls.game

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

abstract class Blob(
    val id: Int,
    var position: Vector2,
    val baseRadius: Float,
    val color: Int
) {
    var radius: Float = baseRadius
    var alive: Boolean = true

    // Voluntary speed boost: while true, size drains (with no floor, on top of the
    // ambient leak) in exchange for extra speed. Both the player and bots can set this.
    var isBoosting: Boolean = false

    // How long isBoosting has been continuously true - drives the ramp-up in
    // effectiveSpeed(). Resets the instant boosting stops, so it's about a single
    // sustained press, not a lifetime total.
    private var boostHoldSeconds: Float = 0f

    // The joystick/AI drives movement directly (joystick magnitude scales speed
    // immediately), but facingDirection still turns gradually toward wherever it's aimed
    // (see steerTowards) instead of snapping straight to the opposite heading, and
    // movement follows that smoothed direction. The exhaust (visual and the push it
    // applies to others) comes out the opposite side of facingDirection.
    var facingDirection: Vector2 = Vector2(0f, -1f)
    var isThrusting: Boolean = false
    var exhaustPhase: Float = 0f

    private var speedBoostTimer: Float = 0f
    private var invisibilityTimer: Float = 0f
    private var shieldTimer: Float = 0f
    private var frozenTimer: Float = 0f
    private var stunnedTimer: Float = 0f

    val isInvisible: Boolean get() = invisibilityTimer > 0f
    val isSpeedBoosted: Boolean get() = speedBoostTimer > 0f
    val isShielded: Boolean get() = shieldTimer > 0f
    val isFrozen: Boolean get() = frozenTimer > 0f
    // Knocked out for a moment by a static discharge striking it (see GameEngine.strike).
    val isStunned: Boolean get() = stunnedTimer > 0f
    // Frozen or stunned: can't drive itself, and can't absorb anyone either.
    val isInert: Boolean get() = isFrozen || isStunned

    // True once a continuously-held sprint has ramped all the way up to its speed cap
    // (see effectiveSpeed) - exposed so the UI layer can detect the moment for an
    // achievement without duplicating the ramp math.
    val isBoostAtMaxPower: Boolean get() = isBoosting && boostHoldSeconds >= GameConfig.BOOST_RAMP_UP_SECONDS

    // How fast the balloon drove itself along facingDirection on its last update (0 while
    // frozen) - pushes from collisions and items come on top of this.
    var currentSpeed: Float = 0f
        private set

    // Static electricity picked up by rubbing against other balloons (see GameEngine.rub), 0..1.
    // Once full it stays full until discharged.
    var staticCharge: Float = 0f
        private set
    val isFullyCharged: Boolean get() = staticCharge >= 1f

    // How long the charge has been sitting full - lets bots let it go after a while.
    var staticFullSeconds: Float = 0f
        private set

    // A single carried/active item slot - picked up like a regular power-up but stored
    // instead of applied immediately, spent later via a dedicated button. Picking up a new
    // one while already holding one replaces it, whatever the two types are.
    var carriedItem: PowerUpType? = null
        private set

    // Permanent stat multipliers from SPEED_UP/AGILITY_UP/POTENCY_UP pickups. Each pickup
    // advances one discrete tier toward its cap (see increasePermanentSpeed/Agility/Potency),
    // so a single pickup always moves the HUD by exactly one pip and stacking stays bounded.
    private var permanentSpeedTier = 0
    private var permanentTurnRateTier = 0
    private var permanentPotencyTier = 0
    var permanentSpeedMultiplier: Float = 1f
        private set
    var permanentTurnRateMultiplier: Float = 1f
        private set

    // Scales REPEL/FREEZE/HOOK's range, and each one's own "intensity" (REPEL's push,
    // FREEZE's duration, HOOK's pull) - see GameEngine's applyRepelBlast/applyFreezeBlast/
    // applyHookPull.
    var permanentPotencyMultiplier: Float = 1f
        private set

    abstract fun decideDirection(engine: GameEngine, dt: Float): Vector2

    open fun update(dt: Float, engine: GameEngine, baseSpeed: Float) {
        if (!alive) return

        if (isInert) {
            frozenTimer = max(0f, frozenTimer - dt)
            stunnedTimer = max(0f, stunnedTimer - dt)
            isThrusting = false
            currentSpeed = 0f
        } else {
            // The balloon always drifts forward on its own - decideDirection's result only
            // steers facingDirection toward wherever it's aimed (see steerTowards), it no
            // longer gates whether movement happens or scales how fast it is. A zero vector
            // (the player's joystick centered/released) just means "no new steering input
            // this frame", not "stop": facingDirection simply keeps whatever heading it had.
            val rawDirection = decideDirection(engine, dt)
            val rawLength = rawDirection.length()

            if (rawLength > 0.05f) {
                val turnRate = GameConfig.TURN_RATE_RADIANS_PER_SECOND * permanentTurnRateMultiplier
                steerTowards(rawDirection.x / rawLength, rawDirection.y / rawLength, turnRate * dt)
            }

            isThrusting = true
            boostHoldSeconds = if (isBoosting) boostHoldSeconds + dt else 0f

            val speed = effectiveSpeed(baseSpeed)
            currentSpeed = speed
            // Mutates position's own fields directly (same as clampToWorld right below)
            // instead of "position += facingDirection * (speed * dt)", which allocated two
            // throwaway Vector2s - unconditional, every alive blob, every single tick.
            val step = speed * dt
            position.x += facingDirection.x * step
            position.y += facingDirection.y * step
            clampToWorld()
        }

        exhaustPhase += dt
        staticFullSeconds = if (isFullyCharged) staticFullSeconds + dt else 0f
        if (speedBoostTimer > 0f) speedBoostTimer = max(0f, speedBoostTimer - dt)
        if (invisibilityTimer > 0f) invisibilityTimer = max(0f, invisibilityTimer - dt)
        if (shieldTimer > 0f) shieldTimer = max(0f, shieldTimer - dt)
    }

    // Turns facingDirection toward the desired heading at a bounded rate instead of snapping -
    // the source of "no abrupt reversals". Updates facingDirection's own fields rather than
    // returning a fresh Vector2, since this runs for every alive blob, every tick.
    private fun steerTowards(desiredX: Float, desiredY: Float, maxTurnRadians: Float) {
        val current = facingDirection
        val currentAngle = atan2(current.y, current.x)
        val desiredAngle = atan2(desiredY, desiredX)
        val twoPi = (Math.PI * 2).toFloat()
        var diff = (desiredAngle - currentAngle) % twoPi
        if (diff > Math.PI.toFloat()) diff -= twoPi
        if (diff < -Math.PI.toFloat()) diff += twoPi
        val clamped = diff.coerceIn(-maxTurnRadians, maxTurnRadians)
        val newAngle = currentAngle + clamped
        current.x = cos(newAngle)
        current.y = sin(newAngle)
    }

    fun clampToWorld() {
        position.x = position.x.coerceIn(radius, GameConfig.WORLD_WIDTH - radius)
        position.y = position.y.coerceIn(radius, GameConfig.WORLD_HEIGHT - radius)
    }

    fun absorb(other: Blob) {
        val newArea = areaOf(radius) + areaOf(other.radius)
        radius = min(GameConfig.MAX_RADIUS, sqrt(newArea / Math.PI.toFloat()))
        other.alive = false
    }

    // Balloons always leak air, in or out of the safe zone - slower inside it, faster
    // outside - so standing still is never truly safe, only "safer" - except while
    // shielded, which pauses this leak entirely (shielded also blocks being absorbed by a
    // bigger balloon - see GameEngine.handlePair). Hitting ZONE_DEATH_RADIUS deflates the
    // balloon for good. Returns true if this was lethal.
    fun applyAmbientDeflation(inSafeZone: Boolean, dt: Float): Boolean {
        if (isShielded) return false
        val rate = if (inSafeZone) {
            GameConfig.AMBIENT_DEFLATE_RATE_PER_SECOND
        } else {
            GameConfig.OUT_OF_ZONE_DEFLATE_RATE_PER_SECOND
        }
        val shrink = radius * rate * dt
        radius -= shrink
        if (radius < GameConfig.ZONE_DEATH_RADIUS) {
            alive = false
            return true
        }
        return false
    }

    // Sprinting works everywhere, any time, with no floor at baseRadius: it always drains
    // size in exchange for speed, and burning all the way down to ZONE_DEATH_RADIUS kills
    // the balloon. Returns true if this drain was lethal.
    fun applyBoostDrain(dt: Float): Boolean {
        val drain = radius * GameConfig.BOOST_DRAIN_RATE_PER_SECOND * dt
        radius -= drain
        if (radius < GameConfig.ZONE_DEATH_RADIUS) {
            alive = false
            return true
        }
        return false
    }

    fun applyPowerUp(type: PowerUpType, growthRadiusBonus: Float = GameConfig.POWERUP_GROWTH_RADIUS_BONUS) {
        when (type) {
            PowerUpType.SHIELD -> shieldTimer = GameConfig.POWERUP_SHIELD_DURATION
            PowerUpType.GROWTH -> {
                radius = min(GameConfig.MAX_RADIUS, radius + growthRadiusBonus)
            }
            PowerUpType.SPEED_UP -> increasePermanentSpeed()
            PowerUpType.AGILITY_UP -> increasePermanentAgility()
            PowerUpType.POTENCY_UP -> increasePermanentPotency()
            PowerUpType.SPEED, PowerUpType.INVISIBILITY, PowerUpType.REPEL,
            PowerUpType.FREEZE, PowerUpType.HOOK -> pickUpCarriedItem(type)
        }
    }

    // The hardest rub against another balloon this tick (see GameEngine.rub), applied once all
    // the tick's collisions are in.
    private var pendingRub = 0f

    fun noteRub(amount: Float) {
        pendingRub = max(pendingRub, amount)
    }

    fun takeRub(): Float {
        val amount = pendingRub
        pendingRub = 0f
        return amount
    }

    // Returns true if this is what filled the charge up.
    fun addStaticCharge(amount: Float): Boolean {
        if (isFullyCharged || amount <= 0f) return false
        staticCharge = min(1f, staticCharge + amount)
        return isFullyCharged
    }

    // Struck by a static discharge: the jolt lets a little air out and knocks the balloon out for
    // a moment. Returns true if what air it lost was the last it could spare.
    fun applyStaticShock(): Boolean {
        stunnedTimer = GameConfig.STATIC_SHOCK_STUN_SECONDS
        radius -= radius * GameConfig.STATIC_SHOCK_DEFLATE_FRACTION
        if (radius < GameConfig.ZONE_DEATH_RADIUS) {
            alive = false
            return true
        }
        return false
    }

    // A discharge with nobody to go to grounds itself through the balloon that let it go: the
    // same knockout as being struck, without losing any air.
    fun applyStaticBackfire() {
        stunnedTimer = GameConfig.STATIC_SHOCK_STUN_SECONDS
    }

    // Releases a full charge. Returns false (and does nothing) unless it was full.
    fun dischargeStatic(): Boolean {
        if (!isFullyCharged) return false
        staticCharge = 0f
        staticFullSeconds = 0f
        return true
    }

    fun pickUpCarriedItem(type: PowerUpType) {
        carriedItem = type
    }

    // Spends whatever's carried, if anything, clearing the slot. Returns the spent item so
    // the caller can apply its actual effect.
    fun consumeCarriedItem(): PowerUpType? {
        val item = carriedItem
        carriedItem = null
        return item
    }

    // These two are only ever invoked from GameEngine.activateCarriedItem, once the player
    // (or bot) actually spends a carried SPEED/INVISIBILITY rather than the instant they
    // pick it up - so a duration is never ticking away unused before it's wanted.
    fun activateSpeedBoost() {
        speedBoostTimer = GameConfig.POWERUP_SPEED_DURATION
    }

    fun activateInvisibility() {
        invisibilityTimer = GameConfig.POWERUP_INVISIBILITY_DURATION
    }

    // Applied to targets caught by someone else's FREEZE, not to oneself.
    fun applyFreeze(duration: Float) {
        frozenTimer = duration
    }

    // Each pickup advances one tier out of PERMANENT_STAT_TIER_COUNT, linearly interpolating
    // toward the cap - a flat, predictable step per pickup instead of a diminishing one.
    private fun increasePermanentSpeed() {
        if (permanentSpeedTier >= GameConfig.PERMANENT_STAT_TIER_COUNT) return
        permanentSpeedTier++
        permanentSpeedMultiplier = 1f +
            (GameConfig.PERMANENT_SPEED_MAX_MULTIPLIER - 1f) * permanentSpeedTier / GameConfig.PERMANENT_STAT_TIER_COUNT
    }

    private fun increasePermanentAgility() {
        if (permanentTurnRateTier >= GameConfig.PERMANENT_STAT_TIER_COUNT) return
        permanentTurnRateTier++
        permanentTurnRateMultiplier = 1f +
            (GameConfig.PERMANENT_TURN_RATE_MAX_MULTIPLIER - 1f) * permanentTurnRateTier / GameConfig.PERMANENT_STAT_TIER_COUNT
    }

    private fun increasePermanentPotency() {
        if (permanentPotencyTier >= GameConfig.PERMANENT_STAT_TIER_COUNT) return
        permanentPotencyTier++
        permanentPotencyMultiplier = 1f +
            (GameConfig.PERMANENT_POTENCY_MAX_MULTIPLIER - 1f) * permanentPotencyTier / GameConfig.PERMANENT_STAT_TIER_COUNT
    }

    private fun effectiveSpeed(baseSpeed: Float): Float {
        // Bigger blobs move slower; smaller ones are more nimble.
        val sizeFactor = (baseRadius / radius).pow(GameConfig.SPEED_SIZE_EXPONENT)
        val powerUpBoost = if (isSpeedBoosted) GameConfig.POWERUP_SPEED_MULTIPLIER else 1f
        // Rewarded as long as there is still any size left to burn - sprinting keeps
        // working right up until it kills the balloon. Ramps from the base multiplier up
        // to the cap the longer it's held continuously (see boostHoldSeconds).
        val dashBoost = if (isBoosting && radius > GameConfig.ZONE_DEATH_RADIUS) {
            val rampProgress = (boostHoldSeconds / GameConfig.BOOST_RAMP_UP_SECONDS).coerceIn(0f, 1f)
            GameConfig.BOOST_SPEED_MULTIPLIER +
                (GameConfig.BOOST_MAX_SPEED_MULTIPLIER - GameConfig.BOOST_SPEED_MULTIPLIER) * rampProgress
        } else {
            1f
        }
        return baseSpeed * sizeFactor * powerUpBoost * dashBoost * permanentSpeedMultiplier
    }

    private fun areaOf(r: Float): Float = Math.PI.toFloat() * r * r
}
