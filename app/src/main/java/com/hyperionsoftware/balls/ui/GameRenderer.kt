package com.hyperionsoftware.balls.ui

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.math.MathUtils
import com.hyperionsoftware.balls.R
import com.hyperionsoftware.balls.achievements.Achievement
import com.hyperionsoftware.balls.achievements.Achievements
import com.hyperionsoftware.balls.audio.RubPlayer
import com.hyperionsoftware.balls.audio.SfxSettings
import com.hyperionsoftware.balls.audio.SoundEffectPlayer
import com.hyperionsoftware.balls.audio.VibrationSettings
import com.hyperionsoftware.balls.challenges.DailyChallenges
import com.hyperionsoftware.balls.challenges.MatchResult
import com.hyperionsoftware.balls.cosmetics.BalloonCord
import com.hyperionsoftware.balls.cosmetics.BalloonSticker
import com.hyperionsoftware.balls.cosmetics.ExhaustStyle
import com.hyperionsoftware.balls.economy.HeliumRewards
import com.hyperionsoftware.balls.economy.Wallet
import com.hyperionsoftware.balls.game.Blob
import com.hyperionsoftware.balls.game.DeathCause
import com.hyperionsoftware.balls.game.GameConfig
import com.hyperionsoftware.balls.game.GameEngine
import com.hyperionsoftware.balls.game.GameListener
import com.hyperionsoftware.balls.game.PowerUp
import com.hyperionsoftware.balls.game.PowerUpType
import com.hyperionsoftware.balls.game.Vector2
import com.hyperionsoftware.balls.records.PersonalRecords
import com.hyperionsoftware.balls.records.RecordType
import com.hyperionsoftware.balls.settings.CosmeticsSettings
import com.hyperionsoftware.balls.settings.DeveloperSettings
import com.hyperionsoftware.balls.ui.gdx.Atlas
import com.hyperionsoftware.balls.ui.gdx.BalloonBodies
import com.hyperionsoftware.balls.ui.gdx.BalloonPainter
import com.hyperionsoftware.balls.ui.gdx.FrameClock
import com.hyperionsoftware.balls.ui.gdx.Painter
import com.hyperionsoftware.balls.ui.gdx.Particles
import com.hyperionsoftware.balls.ui.gdx.TextStyle
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

// Classic mode's match, on libGDX: runs the GameEngine and draws it, all on libGDX's own render
// thread (which is paced by the display, like the old Choreographer loop). Everything that
// isn't drawing - achievements, personal records, daily challenges, sounds, the kill feed - is
// the old GameView's logic carried over unchanged. GameView itself is now just the Android-side
// host: it owns this, forwards input to it, and relays callbacks to the activity.
//
// Threading: GameView's methods run on the UI thread and only ever set the @Volatile request
// fields below; everything else (engine, effect lists, drawing) belongs to the render thread.
class GameRenderer(private val view: GameView) : ApplicationAdapter() {

    class StartParams(
        val botCount: Int,
        val powerUpFrequencyLevel: Int,
        val arenaSize: GameConfig.ArenaSize,
        val skipToFinalRound: Boolean,
        val botAggressivenessLevel: Int,
        val safeZoneShrinkSpeedLevel: Int
    )

    private val context: Context = view.context
    private val density = context.resources.displayMetrics.density

    // Requests from the UI thread, consumed at the top of the next frame.
    @Volatile var pendingStart: StartParams? = null
    @Volatile var paused = false
    private var wasPaused = false
    @Volatile var playerBoosting = false
    @Volatile var activeItemRequested = false
    @Volatile var dischargeRequested = false
    @Volatile var playerDirection: Vector2 = Vector2(0f, 0f)

    private lateinit var painter: Painter
    private lateinit var balloons: BalloonPainter
    private lateinit var particles: Particles
    private lateinit var fx: PowerUpFx
    private lateinit var hud: GameHud
    private val worldCamera = OrthographicCamera()
    private val screenCamera = OrthographicCamera()
    private val clock = FrameClock()
    private val balloonState = BalloonPainter.State()
    private val bodies = BalloonBodies()
    private val rubPlayer = RubPlayer()
    // Sound settings as of the match's start or its last resume - the pause dialog is the only
    // place they can change - rather than read from preferences every frame for the rubbing.
    private var sfxEnabled = false
    private var sfxVolume = 1f
    private var lastChargeStep = -1

    private var engine: GameEngine? = null
    private var matchOver = false
    private var sinceMatchOver = 0f

    // After the player is knocked out: a moment of slow motion on what happened, its cause
    // spelled out, then the camera following whoever did it (and whoever gets them in turn) as
    // the match goes on, until the player taps - only then the game-over screen (see
    // GameView.Callback.onPlayerEliminated). `elapsed` is real time, not the slowed game's.
    private class DeathSequence(val caption: String, var followId: Int, var camX: Float, var camY: Float, val report: () -> Unit) {
        var elapsed = 0f
        // Tapped away: the match freezes where it is, the camera staying put behind whatever
        // the game-over flow shows on top.
        var ended = false
    }
    private var death: DeathSequence? = null
    @Volatile
    var continueRequested = false

    // The player's balloon, when it ran out of air, getting away like a balloon let go of before
    // it's tied: zipping about, shrinking as it empties, then dropping.
    private class LooseBalloon(var x: Float, var y: Float, var heading: Float, val radius: Float, val color: Int, val seed: Float) {
        var elapsed = 0f
        var exhaustPhase = 0f
    }
    private var loose: LooseBalloon? = null
    private val looseState = BalloonPainter.State()
    private var lastBoostAvailable = false
    private var lastCarriedItemType: PowerUpType? = null
    private var botNames: List<String> = emptyList()
    private var selectedSticker: BalloonSticker = BalloonSticker.NONE
    private var selectedCord: BalloonCord = BalloonCord.CLASSIC_GREY
    private var selectedExhaustStyle: ExhaustStyle = ExhaustStyle.CLASSIC
    private var showFps = false
    private val fpsCounter = FpsCounter(density)

    private var countdownActive = false
    private var countdownRemaining = 0f
    private var finalRoundTransitionActive = false
    private var finalRoundTransitionElapsed = 0f
    private var beaconPhase = 0f
    private var elapsedRealTime = 0f

    private class FloatingText(var x: Float, var y: Float, val text: String, val color: Int, var ttl: Float, val maxTtl: Float = ttl)
    private class EffectRipple(
        val x: Float,
        val y: Float,
        val maxRadius: Float,
        val ringColor: Int,
        var ttl: Float,
        val maxTtl: Float = ttl,
        val inward: Boolean = false
    )
    private class AbsorbAnim(
        val startX: Float,
        val startY: Float,
        val startRadius: Float,
        val color: Int,
        val absorber: Blob,
        var elapsed: Float = 0f,
        val duration: Float = 0.45f
    )
    // A brief additive burst of light - where a balloon popped, or an item went off.
    private class Flash(val x: Float, val y: Float, val radius: Float, val color: Int, var ttl: Float, val maxTtl: Float = ttl)
    private class AchievementPopup(val text: String, var ttl: Float, val maxTtl: Float = ttl)
    // A static discharge's bolt from one balloon to another, its ends following both balloons
    // (by id) for as long as it lasts - or, with ids of -1, fixed in place (a discharge
    // crackling into the air around itself). `blocked` ends it on the target's shield instead of
    // its latex.
    private class Bolt(
        val fromId: Int,
        val toId: Int,
        var fromX: Float,
        var fromY: Float,
        var toX: Float,
        var toY: Float,
        val seed: Long,
        val width: Float,
        val blocked: Boolean,
        var ttl: Float,
        val maxTtl: Float = ttl
    )

    private val floatingTexts = mutableListOf<FloatingText>()
    private val effectRipples = mutableListOf<EffectRipple>()
    private val absorbAnims = mutableListOf<AbsorbAnim>()
    private val flashes = mutableListOf<Flash>()
    private val achievementPopups = mutableListOf<AchievementPopup>()
    private val bolts = mutableListOf<Bolt>()
    private val boltRandom = java.util.Random()
    private val boltX = FloatArray(MAX_BOLT_POINTS)
    private val boltY = FloatArray(MAX_BOLT_POINTS)
    private val boltMainX = FloatArray(MAX_BOLT_POINTS)
    private val boltMainY = FloatArray(MAX_BOLT_POINTS)
    private var nextBoltSeed = 1L
    // A strike's jolt: the camera shakes by up to this many pixels, dying away, and the whole
    // screen lights up for an instant.
    private var shake = 0f
    private var screenFlash = 0f
    // The world area on screen last frame - whether a strike is worth a sound and a jolt.
    private var viewLeft = 0f
    private var viewTop = 0f
    private var viewRight = 0f
    private var viewBottom = 0f

    // Per-match latches - see the old GameView for the reasoning, all unchanged.
    private var maxSizeAchievementChecked = false
    private var maxBoostAchievementChecked = false
    private var matchPeakSize = 0
    private var matchBestCombo = 0
    private val announcedRecordsThisMatch = mutableSetOf<RecordType>()

    private val achievementAbsorbStreakTarget = 5
    private val achievementDailyStreakTarget = 3

    // Screen-space text, in dp so it's the same size on every phone.
    private val achievementStyle = TextStyle(13f * density, bold = true, align = TextStyle.Align.CENTER)
    private val countdownStyle = TextStyle(68f * density, bold = true, align = TextStyle.Align.CENTER)
    private val finalRoundTitleStyle = TextStyle(24f * density, bold = true, align = TextStyle.Align.CENTER)
    private val finalRoundWarningStyle = TextStyle(15f * density, bold = true, align = TextStyle.Align.CENTER)
    private val finalRoundCountdownStyle = TextStyle(28f * density, bold = true, align = TextStyle.Align.CENTER)
    private val finalRoundTitle = context.getString(R.string.game_final_round_title)
    private val finalRoundWarning = context.getString(R.string.game_final_round_warning)

    // Whether each balloon (by id) was frozen last frame - to catch the moment it thaws.
    private var wasFrozen = BooleanArray(0)
    // The radius each balloon is drawn at: a balloon that swallows another swells up to its new
    // size over a moment (see SWELL_SECONDS) instead of popping straight to it.
    private var shownRadius = FloatArray(0)
    // Smudges of swallowed balloons' color on the latex of whoever swallowed them, by blob id
    // (see BalloonPainter.Stain).
    private val stains = HashMap<Int, ArrayList<BalloonPainter.Stain>>()

    // Sounds and vibration go out from a thread of their own: starting an AudioTrack or the
    // vibrator is a call into a system service that can take milliseconds, and a discharge's
    // chain sets both off on every hop - on the render thread, that was frames missed.
    private val feedbackThread = HandlerThread("game-feedback").apply { start() }
    private val feedback = Handler(feedbackThread.looper)

    private val vibrator: Vibrator by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }
    // Only ever touched on the feedback thread.
    private val soundEffectPlayer: SoundEffectPlayer by lazy { SoundEffectPlayer(context) }
    private var soundEffectPlayerCreated = false

    override fun create() {
        painter = Painter()
        particles = Particles(PARTICLE_CAPACITY)
        balloons = BalloonPainter(painter, particles)
        fx = PowerUpFx(painter, particles, balloons) { id -> visibleState(id) }
        hud = GameHud(painter, density)
        resize(Gdx.graphics.width, Gdx.graphics.height)
    }

    override fun resize(width: Int, height: Int) {
        worldCamera.setToOrtho(true, width.toFloat(), height.toFloat())
        screenCamera.setToOrtho(true, width.toFloat(), height.toFloat())
    }

    override fun resume() {
        // Whatever time passed while the app was in the background isn't game time.
        clock.reset()
        fpsCounter.reset()
    }

    override fun dispose() {
        if (::painter.isInitialized) painter.dispose()
    }

    // Called by GameView when the view goes away - on the UI thread, after rendering stopped.
    fun releaseAudio() {
        feedback.post {
            if (soundEffectPlayerCreated) soundEffectPlayer.release()
        }
        feedbackThread.quitSafely()
        rubPlayer.release()
    }

    // Stops the rubbing squeak right away - the match is being paused or left.
    fun silenceRubbing() {
        rubPlayer.silence()
    }

    override fun render() {
        pendingStart?.let {
            pendingStart = null
            startMatch(it)
        }
        val engine = engine
        val width = Gdx.graphics.width.toFloat()
        val height = Gdx.graphics.height.toFloat()
        Gdx.gl.glClearColor(BACKGROUND_R, BACKGROUND_G, BACKGROUND_B, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        if (engine == null || width <= 0f || height <= 0f) return

        if (paused != wasPaused) {
            // Coming back from a pause: neither the game clock nor the FPS counter should count
            // the time spent paused as a frame.
            wasPaused = paused
            clock.reset()
            fpsCounter.reset()
            if (paused) rubPlayer.silence() else readSfxSettings()
        }
        val realDt = if (paused) 0f else clock.next(Gdx.graphics.deltaTime)
        val death = death
        if (death != null) {
            death.elapsed += realDt
            if (continueRequested && !death.ended && death.elapsed > DEATH_TAP_GRACE_SECONDS) endDeathSequence(death)
        }
        continueRequested = false
        val dt = realDt * (if (death != null) deathTimeScale(death.elapsed) else 1f)
        if (!paused) step(engine, dt)
        painter.beginFrame()
        draw(engine, dt, width, height)
        // Once the match is over, keep animating only long enough for the last effects to play
        // out, then stop redrawing a frame nobody is playing anymore (GameView turns continuous
        // rendering back on if it's ever resumed).
        if (matchOver && this.death?.ended != false) {
            sinceMatchOver += dt
            if (sinceMatchOver > SETTLE_AFTER_END_SECONDS) Gdx.graphics.isContinuousRendering = false
        }
    }

    private fun step(engine: GameEngine, dt: Float) {
        engine.player.isBoosting = playerBoosting
        engine.player.inputDirection = playerDirection
        if (activeItemRequested) {
            activeItemRequested = false
            engine.activateCarriedItem(engine.player)
        }
        if (dischargeRequested) {
            dischargeRequested = false
            engine.dischargeStatic(engine.player)
        }
        if (countdownActive) {
            countdownRemaining -= dt
            if (countdownRemaining <= 0f) countdownActive = false
        } else if (finalRoundTransitionActive) {
            finalRoundTransitionElapsed += dt
            if (finalRoundTransitionElapsed >= GameConfig.FINAL_ROUND_BANNER_SECONDS) {
                finalRoundTransitionActive = false
            }
        } else if (!matchOver || death?.ended == false) {
            engine.update(dt)
            checkBoostAvailability(engine)
            checkCarriedItemAvailability(engine)
            checkStaticCharge(engine)
        }
    }

    private fun startMatch(params: StartParams) {
        floatingTexts.clear()
        effectRipples.clear()
        absorbAnims.clear()
        flashes.clear()
        achievementPopups.clear()
        bolts.clear()
        shake = 0f
        screenFlash = 0f
        particles.clear()
        fx.clear()
        wasFrozen = BooleanArray(params.botCount + 1)
        shownRadius = FloatArray(params.botCount + 1)
        stains.clear()
        maxSizeAchievementChecked = false
        maxBoostAchievementChecked = false
        matchPeakSize = 0
        matchBestCombo = 0
        announcedRecordsThisMatch.clear()
        finalRoundTransitionActive = false
        finalRoundTransitionElapsed = 0f
        // Skip-to-final-round testing gets its own dramatic entrance instead of the plain
        // match-start countdown - showing both back to back would be redundant.
        countdownActive = !params.skipToFinalRound
        countdownRemaining = GameConfig.COUNTDOWN_SECONDS
        lastBoostAvailable = false
        lastCarriedItemType = null
        matchOver = false
        sinceMatchOver = 0f
        death = null
        loose = null
        continueRequested = false
        worldCamera.zoom = 1f
        activeItemRequested = false
        dischargeRequested = false
        lastChargeStep = -1
        bodies.clear()
        readSfxSettings()
        // Every sound built up front, off this thread, so none is synthesized the first time
        // it's needed in the middle of play.
        feedback.post {
            soundEffectPlayerCreated = true
            soundEffectPlayer.warmUp()
        }
        hud.reset()
        botNames = BotNames.generate(params.botCount)
        selectedSticker = CosmeticsSettings.getSelectedSticker(context)
        selectedCord = CosmeticsSettings.getSelectedCord(context)
        selectedExhaustStyle = CosmeticsSettings.getSelectedExhaustStyle(context)
        showFps = DeveloperSettings.isEnabled(context)
        bodies.intensity = DeveloperSettings.getDeformationPercent(context) / 100f
        fpsCounter.reset()
        clock.reset()
        engine = GameEngine(
            botCount = params.botCount,
            powerUpFrequencyLevel = params.powerUpFrequencyLevel,
            arenaSize = params.arenaSize,
            skipToFinalRound = params.skipToFinalRound,
            playerColor = CosmeticsSettings.getSelectedColor(context).colorInt,
            botAggressivenessLevel = params.botAggressivenessLevel,
            safeZoneShrinkSpeedLevel = params.safeZoneShrinkSpeedLevel,
            listener = matchListener
        )
    }

    private val matchListener = object : GameListener {
        override fun onVibrate() {
            vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
        }

        override fun onAbsorb(x: Float, y: Float, sizeGain: Int, byPlayer: Boolean, absorberId: Int, victimId: Int) {
            val engine = engine ?: return
            val color = if (byPlayer) PLAYER_GAIN_COLOR else Color.WHITE
            floatingTexts.add(FloatingText(x, y, "+$sizeGain", color, 1.2f))
            if (byPlayer) {
                vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 40, 60), -1))
                playSound(SoundEffectPlayer.Effect.ABSORB)
                unlockAchievement(Achievement.FIRST_ABSORB)
                checkLiveRecord(RecordType.ABSORPTIONS, engine.playerOpponentsAbsorbed)
            }
            val kind = when {
                byPlayer -> GameHud.FeedKind.PLAYER_GAIN
                victimId == engine.player.id -> GameHud.FeedKind.PLAYER_LOSS
                else -> GameHud.FeedKind.OTHER
            }
            hud.addFeed(context.getString(R.string.game_feed_absorbed, blobLabel(absorberId), blobLabel(victimId)), kind)

            val victim = engine.blobs.find { it.id == victimId }
            val absorber = engine.blobs.find { it.id == absorberId }
            stains.remove(victimId)
            death?.let { if (it.followId == victimId) it.followId = absorberId }
            if (victim != null && absorber != null) {
                // Where, on the absorber's latex, the other one went in - kept relative to the
                // way it faces, so the smudge turns with it.
                val angle = MathUtils.atan2(y - absorber.position.y, x - absorber.position.x)
                val heading = MathUtils.atan2(absorber.facingDirection.y, absorber.facingDirection.x)
                val list = stains.getOrPut(absorberId) { ArrayList() }
                if (list.size >= MAX_STAINS) list.removeAt(0)
                val share = (victim.radius / absorber.radius).coerceIn(0.25f, 0.85f)
                list.add(BalloonPainter.Stain(angle - heading, victim.color, share, beaconPhase))
                if (isNearView(x, y, victim.radius)) {
                    absorbAnims.add(AbsorbAnim(x, y, victim.radius, victim.color, absorber))
                    bodies.gulp(absorberId, angle, share * 2f)
                    popBurst(x, y, victim.radius, victim.color)
                }
            }
        }

        override fun onComboAchieved(x: Float, y: Float, comboCount: Int, byPlayer: Boolean) {
            val color = if (byPlayer) Color.parseColor("#FFD54F") else Color.parseColor("#FFF59D")
            floatingTexts.add(FloatingText(x, y, context.getString(R.string.game_combo, comboCount), color, 1.6f))
            if (byPlayer) {
                vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 40, 60), -1))
                playSound(SoundEffectPlayer.Effect.COMBO)
                if (comboCount >= 3) unlockAchievement(Achievement.COMBO_MASTER)
                matchBestCombo = maxOf(matchBestCombo, comboCount)
                checkLiveRecord(RecordType.COMBO, matchBestCombo)
            }
        }

        override fun onPowerUpCollected(x: Float, y: Float, type: PowerUpType, byPlayer: Boolean, collectorId: Int) {
            val engine = engine ?: return
            if (isNearView(x, y, GameConfig.POWERUP_RADIUS)) {
                floatingTexts.add(FloatingText(x, y, powerUpLabel(type), Color.parseColor("#FFD54F"), 1.4f))
                sparkBurst(x, y, powerUpColor(type), 9)
                fx.collected(collectorId, type)
            }
            if (byPlayer) {
                when (type) {
                    PowerUpType.SPEED_UP -> hud.flashStat(0)
                    PowerUpType.AGILITY_UP -> hud.flashStat(1)
                    PowerUpType.POTENCY_UP -> hud.flashStat(2)
                    else -> {}
                }
                vibrate(VibrationEffect.createOneShot(35, 90))
                playSound(SoundEffectPlayer.Effect.POWERUP)
                when (type) {
                    // SHIELD is never a regular spawn, only ever a supply drop - so collecting
                    // one always means this.
                    PowerUpType.SHIELD -> unlockAchievement(Achievement.SUPPLY_DROP)
                    PowerUpType.SPEED_UP -> if (engine.player.permanentSpeedMultiplier >= GameConfig.PERMANENT_SPEED_MAX_MULTIPLIER) {
                        unlockAchievement(Achievement.MAX_SPEED_STAT)
                    }
                    PowerUpType.AGILITY_UP -> if (engine.player.permanentTurnRateMultiplier >=
                        GameConfig.PERMANENT_TURN_RATE_MAX_MULTIPLIER
                    ) {
                        unlockAchievement(Achievement.MAX_AGILITY_STAT)
                    }
                    PowerUpType.POTENCY_UP -> if (engine.player.permanentPotencyMultiplier >=
                        GameConfig.PERMANENT_POTENCY_MAX_MULTIPLIER
                    ) {
                        unlockAchievement(Achievement.MAX_POTENCY_STAT)
                    }
                    else -> {}
                }
            }
        }

        override fun onActiveItemUsed(
            x: Float,
            y: Float,
            type: PowerUpType,
            byPlayer: Boolean,
            sourceRadius: Float,
            sourcePotencyMultiplier: Float,
            sourceId: Int
        ) {
            val label = when (type) {
                PowerUpType.REPEL -> context.getString(R.string.game_active_repelled)
                PowerUpType.FREEZE -> context.getString(R.string.game_active_frozen)
                PowerUpType.HOOK -> context.getString(R.string.game_active_hooked)
                PowerUpType.SPEED -> context.getString(R.string.game_active_speed)
                PowerUpType.INVISIBILITY -> context.getString(R.string.game_active_invisibility)
                else -> return
            }
            val color = powerUpColor(type)
            // The area effects' waves reach exactly as far as GameEngine.reachRangeFromCenter
            // does (including POTENCY_UP's multiplier), so they always show the effect's real reach.
            val range = when (type) {
                PowerUpType.REPEL ->
                    sourceRadius + GameConfig.BASE_RADIUS * GameConfig.REPEL_RANGE_MULTIPLIER * sourcePotencyMultiplier
                PowerUpType.FREEZE ->
                    sourceRadius + GameConfig.BASE_RADIUS * GameConfig.FREEZE_RANGE_MULTIPLIER * sourcePotencyMultiplier
                PowerUpType.HOOK ->
                    sourceRadius + GameConfig.BASE_RADIUS * GameConfig.HOOK_RANGE_MULTIPLIER * sourcePotencyMultiplier
                else -> sourceRadius
            }
            if (byPlayer || isNearView(x, y, range)) {
                floatingTexts.add(FloatingText(x, y, label, color, 1.2f))
                fx.used(sourceId, type, x, y, sourceRadius, range)
                // HOOK's reach closing in on whoever it would catch.
                if (type == PowerUpType.HOOK) effectRipples.add(EffectRipple(x, y, range, color, 0.4f, inward = true))
            }
            if (byPlayer) {
                vibrate(VibrationEffect.createOneShot(35, 90))
                playSound(SoundEffectPlayer.Effect.ACTIVE_ITEM)
                when (type) {
                    PowerUpType.SPEED -> unlockAchievement(Achievement.USE_SPEED)
                    PowerUpType.INVISIBILITY -> unlockAchievement(Achievement.USE_INVISIBILITY)
                    PowerUpType.REPEL -> unlockAchievement(Achievement.USE_REPEL)
                    PowerUpType.FREEZE -> unlockAchievement(Achievement.USE_FREEZE)
                    PowerUpType.HOOK -> unlockAchievement(Achievement.USE_HOOK)
                    else -> {}
                }
            }
        }

        override fun onItemHit(type: PowerUpType, sourceId: Int, targetId: Int, fromX: Float, fromY: Float, toX: Float, toY: Float) {
            val target = engine?.blobs?.firstOrNull { it.id == targetId } ?: return
            if (!isNearView(fromX, fromY, target.radius) && !isNearView(toX, toY, target.radius)) return
            fx.hit(type, sourceId, targetId, fromX, fromY, toX, toY, target.radius, target.color)
            // A shove or a yank jolts the latex.
            if (type != PowerUpType.FREEZE) bodies.shock(targetId)
        }

        override fun onZoneDeath(x: Float, y: Float, wasPlayer: Boolean) {
            floatingTexts.add(FloatingText(x, y, context.getString(R.string.game_zone_death), Color.parseColor("#B71C1C"), 1.3f))
            deflateBurst(x, y)
        }

        override fun onDeflateDeath(x: Float, y: Float, wasPlayer: Boolean) {
            floatingTexts.add(FloatingText(x, y, context.getString(R.string.game_deflate_death), Color.parseColor("#FF6F00"), 1.3f))
            deflateBurst(x, y)
        }

        override fun onGameOver(
            playerWon: Boolean,
            finalRadius: Float,
            playersRemaining: Int,
            opponentsAbsorbed: Int,
            elapsedSeconds: Float,
            reachedFinalRound: Boolean
        ) {
            matchOver = true
            playSound(if (playerWon) SoundEffectPlayer.Effect.GAME_OVER_WIN else SoundEffectPlayer.Effect.GAME_OVER_LOSE)
            if (playerWon) unlockAchievement(Achievement.FIRST_WIN)
            if (playerWon && opponentsAbsorbed == 0) unlockAchievement(Achievement.PACIFIST_VICTORY)
            if (opponentsAbsorbed >= achievementAbsorbStreakTarget) unlockAchievement(Achievement.ABSORB_STREAK)
            // Recorded here rather than in GameActivity, so the streak is already up to date by
            // the time DAILY_DEDICATION checks it just below.
            val justCompletedDailyChallenge = DailyChallenges.recordMatchResult(
                context,
                MatchResult(playerWon, finalRadius.toInt(), opponentsAbsorbed, elapsedSeconds.toInt(), reachedFinalRound)
            )
            if (justCompletedDailyChallenge) Wallet.add(context, HeliumRewards.DAILY_CHALLENGE_BONUS)
            if (DailyChallenges.streak(context) >= achievementDailyStreakTarget) unlockAchievement(Achievement.DAILY_DEDICATION)
            // Silent catch-ups, no popup - see the old GameView for why each one lives here.
            PersonalRecords.tryBeat(context, RecordType.SIZE, finalRadius.toInt())
            PersonalRecords.tryBeat(context, RecordType.LONGEST_MATCH, elapsedSeconds.toInt())
            PersonalRecords.tryBeat(context, RecordType.DAILY_STREAK, DailyChallenges.streak(context))
            if (playerWon) PersonalRecords.incrementTotalWins(context)
            val report = {
                view.post {
                    view.callback?.onGameOver(
                        playerWon, finalRadius.toInt(), playersRemaining, opponentsAbsorbed, elapsedSeconds.toInt(), reachedFinalRound
                    )
                }
                Unit
            }
            val engine = engine
            if (playerWon || engine == null) {
                report()
            } else {
                startDeathSequence(engine, report)
            }
        }

        override fun onStaticFullyCharged(x: Float, y: Float, byPlayer: Boolean) {
            if (!byPlayer) return
            floatingTexts.add(FloatingText(x, y, context.getString(R.string.game_static_charged), STATIC_COLOR, 1.3f))
            vibrate(VibrationEffect.createWaveform(longArrayOf(0, 25, 30, 25, 30, 45), -1))
            playSound(SoundEffectPlayer.Effect.STATIC_CHARGED)
        }

        override fun onStaticDischarged(x: Float, y: Float, byPlayer: Boolean, radius: Float) {
            if (byPlayer || isNearView(x, y, radius * 3f)) staticBurst(x, y, radius)
            if (byPlayer) {
                vibrate(VibrationEffect.createWaveform(longArrayOf(0, 60, 30, 30), -1))
                playSound(SoundEffectPlayer.Effect.STATIC_DISCHARGE)
                shake = max(shake, 9f)
                screenFlash = max(screenFlash, 0.14f)
            } else if (isVisible(x, y, radius * 3f, viewLeft, viewTop, viewRight, viewBottom)) {
                playSound(SoundEffectPlayer.Effect.STATIC_DISCHARGE)
            }
        }

        override fun onStaticBackfire(blobId: Int, x: Float, y: Float, radius: Float, byPlayer: Boolean) {
            if (byPlayer || isNearView(x, y, radius * 3f)) backfireBurst(x, y, radius)
            bodies.shock(blobId)
            if (byPlayer) {
                playSound(SoundEffectPlayer.Effect.STATIC_ZAP)
                vibrate(VibrationEffect.createWaveform(longArrayOf(0, 30, 20, 50, 20, 80, 30, 40), -1))
                shake = max(shake, 18f)
                screenFlash = max(screenFlash, 0.2f)
                floatingTexts.add(FloatingText(x, y - radius, context.getString(R.string.game_static_backfire), STATIC_COLOR, 1.4f))
            } else if (isVisible(x, y, radius * 3f, viewLeft, viewTop, viewRight, viewBottom)) {
                playSound(SoundEffectPlayer.Effect.STATIC_ZAP)
                shake = max(shake, 6f)
            }
        }

        override fun onStaticArc(
            fromId: Int,
            toId: Int,
            fromX: Float,
            fromY: Float,
            toX: Float,
            toY: Float,
            byPlayer: Boolean,
            hitPlayer: Boolean,
            blocked: Boolean
        ) {
            val engine = engine ?: return
            val target = engine.blobs.firstOrNull { it.id == toId } ?: return
            val involvesPlayer = byPlayer || hitPlayer
            val onScreen = isVisible(toX, toY, target.radius * 3f, viewLeft, viewTop, viewRight, viewBottom) ||
                isVisible(fromX, fromY, target.radius * 3f, viewLeft, viewTop, viewRight, viewBottom)
            // A chain racing through a crowd of bots across the arena is nothing anyone can
            // see - only the bolts near the screen are worth their sparks, flashes and smoke.
            if (involvesPlayer || isNearView(fromX, fromY, toX, toY, target.radius * 3f)) {
                bolts.add(Bolt(fromId, toId, fromX, fromY, toX, toY, nextBoltSeed++, BOLT_WIDTH, blocked, BOLT_SECONDS))
                strikeBurst(toX, toY, target.radius, blocked)
            }
            if (!blocked) bodies.shock(toId)
            if (involvesPlayer || onScreen) {
                playSound(SoundEffectPlayer.Effect.STATIC_ZAP)
                shake = max(shake, if (hitPlayer && !blocked) 22f else if (fromId == 0) 12f else 6f)
                // The screen lights up for the strikes that matter to the player - the first bolt
                // of their own discharge and any bolt hitting them - and only faintly for the rest
                // of a chain, which would otherwise keep the whole screen washed out.
                val flash = if (hitPlayer || fromId == 0) 0.2f else 0.06f
                screenFlash = max(screenFlash, flash)
            }
            if (hitPlayer && !blocked) {
                vibrate(VibrationEffect.createWaveform(longArrayOf(0, 30, 20, 50, 20, 80, 30, 40), -1))
                floatingTexts.add(FloatingText(toX, toY - target.radius, context.getString(R.string.game_static_zapped), STATIC_COLOR, 1.3f))
            } else if (byPlayer && !blocked) {
                vibrate(VibrationEffect.createOneShot(40, 160))
            }
        }

        override fun onFinalRoundStarted() {
            finalRoundTransitionActive = true
            finalRoundTransitionElapsed = 0f
            vibrate(VibrationEffect.createWaveform(longArrayOf(0, 120, 80, 120, 80, 200), -1))
            playSound(SoundEffectPlayer.Effect.FINAL_ROUND_ALERT)
            unlockAchievement(Achievement.FINAL_ROUND)
            view.post { view.callback?.onFinalRoundStarted() }
        }
    }

    // ---- Effects -------------------------------------------------------------------------

    // A popped balloon: confetti in its color flying out, a few bright sparks and a flash.
    private fun popBurst(x: Float, y: Float, radius: Float, color: Int) {
        val pieces = 8
        for (i in 0 until pieces) {
            val angle = MathUtils.random(MathUtils.PI2)
            val speed = MathUtils.random(160f, 420f) * (0.6f + radius / 120f)
            particles.spawn(
                Particles.Kind.CONFETTI, x, y,
                MathUtils.cos(angle) * speed, MathUtils.sin(angle) * speed,
                MathUtils.random(0.5f, 0.85f),
                MathUtils.random(9f, 16f), 7f,
                if (i % 4 == 0) BalloonPainter.darken(color, 0.7f) else color,
                drag = 3.2f
            )
        }
        sparkBurst(x, y, Color.WHITE, 6)
        flashes.add(Flash(x, y, radius * 2.2f, color, 0.3f))
    }

    private fun sparkBurst(x: Float, y: Float, color: Int, count: Int) {
        for (i in 0 until count) {
            val angle = MathUtils.random(MathUtils.PI2)
            val speed = MathUtils.random(120f, 300f)
            particles.spawn(
                Particles.Kind.SPARK, x, y,
                MathUtils.cos(angle) * speed, MathUtils.sin(angle) * speed,
                MathUtils.random(0.3f, 0.55f),
                MathUtils.random(18f, 30f), 4f,
                color,
                drag = 4f
            )
        }
    }

    // A static charge let go all at once: a crackling flash, sparks flying off in every
    // direction, a ring of light spreading out from the balloon and a few stray bolts lashing
    // out into the air around it.
    private fun staticBurst(x: Float, y: Float, radius: Float) {
        flashes.add(Flash(x, y, radius * 2.6f, STATIC_COLOR, 0.25f))
        flashes.add(Flash(x, y, radius * 1.4f, Color.WHITE, 0.12f))
        effectRipples.add(EffectRipple(x, y, radius * 2.4f, STATIC_COLOR, 0.35f))
        effectRipples.add(EffectRipple(x, y, radius * 3.6f, STATIC_GLOW_COLOR, 0.5f))
        repeat(4) {
            val angle = MathUtils.random(MathUtils.PI2)
            val reach = radius * MathUtils.random(1.6f, 2.8f)
            bolts.add(
                Bolt(
                    -1, -1,
                    x + MathUtils.cos(angle) * radius * 0.9f, y + MathUtils.sin(angle) * radius * 0.9f,
                    x + MathUtils.cos(angle) * reach, y + MathUtils.sin(angle) * reach,
                    nextBoltSeed++, BOLT_WIDTH * 0.55f, false, MathUtils.random(0.14f, 0.26f)
                )
            )
        }
        for (i in 0 until 14) {
            val angle = MathUtils.random(MathUtils.PI2)
            val speed = MathUtils.random(220f, 520f)
            particles.spawn(
                Particles.Kind.SPARK,
                x + MathUtils.cos(angle) * radius, y + MathUtils.sin(angle) * radius,
                MathUtils.cos(angle) * speed, MathUtils.sin(angle) * speed,
                MathUtils.random(0.18f, 0.4f),
                MathUtils.random(14f, 26f), 3f,
                Color.WHITE, STATIC_COLOR,
                drag = 4.5f
            )
        }
    }

    // A discharge with nowhere to go turns back on its balloon: bolts lash in at it from all
    // around, and it takes the strike itself.
    private fun backfireBurst(x: Float, y: Float, radius: Float) {
        repeat(5) {
            val angle = MathUtils.random(MathUtils.PI2)
            val reach = radius * MathUtils.random(2.2f, 3.2f)
            val landing = angle + MathUtils.random(-0.5f, 0.5f)
            bolts.add(
                Bolt(
                    -1, -1,
                    x + MathUtils.cos(angle) * reach, y + MathUtils.sin(angle) * reach,
                    x + MathUtils.cos(landing) * radius * 0.85f, y + MathUtils.sin(landing) * radius * 0.85f,
                    nextBoltSeed++, BOLT_WIDTH * 0.7f, false, MathUtils.random(0.25f, 0.4f)
                )
            )
        }
        strikeBurst(x, y, radius, false)
    }

    // Where a bolt lands: a white-hot flash, a shower of sparks, a shockwave and a puff of
    // scorched air - or, on a shield, a cold blue splash and nothing gets through.
    private fun strikeBurst(x: Float, y: Float, radius: Float, blocked: Boolean) {
        val color = if (blocked) SHIELD_STRIKE_COLOR else STATIC_COLOR
        // A big balloon's flash and smoke are capped: every extra pixel of them is blended, and
        // a chain through big balloons stacks several at once.
        flashes.add(Flash(x, y, min(radius * 3.2f, MAX_STRIKE_FLASH_RADIUS), color, 0.32f))
        flashes.add(Flash(x, y, radius * 1.5f, Color.WHITE, 0.14f))
        effectRipples.add(EffectRipple(x, y, radius * 2.8f, color, 0.4f))
        for (i in 0 until 18) {
            val angle = MathUtils.random(MathUtils.PI2)
            val speed = MathUtils.random(260f, 680f)
            particles.spawn(
                Particles.Kind.SPARK,
                x + MathUtils.cos(angle) * radius * 0.8f, y + MathUtils.sin(angle) * radius * 0.8f,
                MathUtils.cos(angle) * speed, MathUtils.sin(angle) * speed,
                MathUtils.random(0.2f, 0.5f),
                MathUtils.random(14f, 30f), 3f,
                Color.WHITE, color,
                drag = 4f
            )
        }
        if (blocked) return
        val smokeSize = min(radius * 1.6f, MAX_STRIKE_SMOKE_SIZE)
        for (i in 0 until 4) {
            val angle = MathUtils.random(MathUtils.PI2)
            val speed = MathUtils.random(40f, 120f)
            particles.spawn(
                Particles.Kind.SMOKE, x, y,
                MathUtils.cos(angle) * speed, MathUtils.sin(angle) * speed,
                MathUtils.random(0.5f, 0.9f),
                smokeSize * 0.3f, smokeSize,
                SCORCH_SMOKE_COLOR,
                alpha = 0.4f,
                drag = 2f
            )
        }
    }

    // A balloon running out of air: a last little sigh of smoke.
    private fun deflateBurst(x: Float, y: Float) {
        for (i in 0 until 10) {
            val angle = MathUtils.random(MathUtils.PI2)
            val speed = MathUtils.random(30f, 110f)
            particles.spawn(
                Particles.Kind.SMOKE, x, y,
                MathUtils.cos(angle) * speed, MathUtils.sin(angle) * speed,
                MathUtils.random(0.6f, 1.1f),
                22f, 70f,
                DEFLATE_SMOKE_COLOR,
                alpha = 0.35f,
                drag = 1.5f
            )
        }
    }

    // ---- Death sequence ----------------------------------------------------------------------

    private fun startDeathSequence(engine: GameEngine, report: () -> Unit) {
        val player = engine.player
        val killer = engine.playerKillerId
        val killerName = if (killer >= 0) blobLabel(killer) else ""
        val caption = when (engine.playerDeathCause) {
            DeathCause.ABSORBED -> context.getString(R.string.death_absorbed_by, killerName)
            DeathCause.ZAPPED -> context.getString(R.string.death_zapped_by, killerName)
            DeathCause.ZONE -> context.getString(R.string.death_zone)
            DeathCause.SPRINTED_DRY -> context.getString(R.string.death_sprinted_dry)
            DeathCause.DEFLATED, null -> context.getString(R.string.death_deflated)
        }
        death = DeathSequence(caption, killer, player.position.x, player.position.y, report)
        // Run out of air (rather than swallowed): it gets away, the way a balloon let go does.
        if (engine.playerDeathCause != DeathCause.ABSORBED) {
            loose = LooseBalloon(
                player.position.x, player.position.y,
                MathUtils.atan2(player.facingDirection.y, player.facingDirection.x),
                max(player.radius, LOOSE_MIN_RADIUS), player.color, MathUtils.random(10f)
            )
            view.post { view.setDeathHiss(true) }
        }
        shake = max(shake, 10f)
        val absorbed = engine.playerOpponentsAbsorbed
        val elapsed = engine.matchElapsed.toInt()
        val finalRound = engine.isFinalRoundActive
        view.post { view.callback?.onPlayerEliminated(absorbed, elapsed, finalRound) }
    }

    private fun endDeathSequence(sequence: DeathSequence) {
        sequence.ended = true
        if (loose != null) {
            loose = null
            view.post { view.setDeathHiss(false) }
        }
        sequence.report()
    }

    // Slow motion right as it happens, easing back to full speed.
    private fun deathTimeScale(elapsed: Float): Float {
        if (elapsed < DEATH_SLOW_SECONDS) return DEATH_SLOW_SCALE
        val t = ((elapsed - DEATH_SLOW_SECONDS) / DEATH_EASE_SECONDS).coerceAtMost(1f)
        return DEATH_SLOW_SCALE + (1f - DEATH_SLOW_SCALE) * t * t * (3f - 2f * t)
    }

    // Closing in on the scene, then backing off a little to watch the match go on.
    private fun deathZoom(elapsed: Float): Float {
        val closeIn = smoothStep((elapsed / 0.6f).coerceIn(0f, 1f))
        val backOff = smoothStep(((elapsed - 2.4f) / 1f).coerceIn(0f, 1f))
        return 1f - DEATH_ZOOM_IN * closeIn + (DEATH_ZOOM_IN - DEATH_ZOOM_WATCH) * backOff
    }

    private fun smoothStep(t: Float): Float = t * t * (3f - 2f * t)

    // Where the camera wants to be while the player watches: the loose balloon while it's still
    // flying, then whoever it's following - and if that one's gone, the nearest balloon left.
    private fun deathCameraTarget(engine: GameEngine, sequence: DeathSequence, realDt: Float) {
        var tx = sequence.camX
        var ty = sequence.camY
        val loose = loose
        if (loose != null) {
            tx = loose.x
            ty = loose.y
        } else {
            var followed = engine.blobs.firstOrNull { it.id == sequence.followId && it.alive }
            if (followed == null) {
                followed = engine.blobs.filter { it.alive && it !== engine.player }
                    .minByOrNull { hypot(it.position.x - sequence.camX, it.position.y - sequence.camY) }
                sequence.followId = followed?.id ?: -1
            }
            if (followed != null) {
                tx = followed.position.x
                ty = followed.position.y
            }
        }
        val k = 1f - exp(-realDt / DEATH_CAMERA_SMOOTHING)
        sequence.camX += (tx - sequence.camX) * k
        sequence.camY += (ty - sequence.camY) * k
    }

    private fun updateLooseBalloon(dt: Float) {
        val b = loose ?: return
        b.elapsed += dt
        b.exhaustPhase += dt
        val life = b.elapsed / LOOSE_SECONDS
        if (life >= 1f) {
            loose = null
            deflateBurst(b.x, b.y)
            view.post { view.setDeathHiss(false) }
            return
        }
        // Erratic, like the real thing: the jet swings the neck about as it goes.
        val turn = 5f * sin(b.elapsed * 9f + b.seed) + 3f * sin(b.elapsed * 23f + b.seed * 2f)
        b.heading += turn * dt
        val speed = LOOSE_SPEED * (1f - 0.6f * life)
        b.x += MathUtils.cos(b.heading) * speed * dt
        b.y += MathUtils.sin(b.heading) * speed * dt
    }

    private fun looseBalloonState(b: LooseBalloon): BalloonPainter.State = looseState.apply {
        val life = (b.elapsed / LOOSE_SECONDS).coerceIn(0f, 1f)
        x = b.x
        y = b.y
        // Emptying as it goes; at the very end it drops away - shrinking out of sight below.
        val drop = ((life - 0.85f) / 0.15f).coerceIn(0f, 1f)
        radius = b.radius * (1f - 0.55f * life) * (1f - 0.5f * drop)
        facingX = MathUtils.cos(b.heading)
        facingY = MathUtils.sin(b.heading)
        color = b.color
        alpha = 1f - drop
        exhaustPhase = b.exhaustPhase
        isThrusting = drop < 1f
        isBoosting = life < 0.85f
        isFrozen = false
        isStunned = false
        isShielded = false
        isSpeedBoosted = false
        isInvisible = false
        sticker = selectedSticker
        cordColor = selectedCord.colorInt
        exhaustStyle = selectedExhaustStyle
        body = null
        charge = 0f
        seed = 7
        stains = null
        val speed = LOOSE_SPEED * (1f - 0.6f * life)
        velocityX = facingX * speed
        velocityY = facingY * speed
    }

    // The cause, big, near the top of the field; who's being watched under it; and the prompt
    // to tap at the bottom, once the moment has had time to sink in.
    private fun drawDeathCaption(width: Float, height: Float, text: Boolean) {
        val sequence = death?.takeIf { !it.ended } ?: return
        val appear = smoothStep((sequence.elapsed / 0.4f).coerceIn(0f, 1f))
        val y = hud.barHeight + (height - hud.barHeight) * 0.16f
        if (!text) {
            painter.color(Color.BLACK, 0.45f * appear)
            painter.rect(0f, y - 44f * density, width, 78f * density)
            return
        }
        val punch = 1f + 0.3f * (1f - appear)
        painter.text(sequence.caption, width / 2f, y, finalRoundTitleStyle, DEATH_CAPTION_COLOR, appear, punch)
        val engine = engine
        if (loose == null && engine != null && sequence.followId >= 0 && sequence.elapsed > 1f) {
            val watching = context.getString(R.string.death_watching, blobLabel(sequence.followId))
            painter.text(watching, width / 2f, y + 24f * density, finalRoundWarningStyle, Color.WHITE, 0.85f * appear)
        }
        if (sequence.elapsed > DEATH_PROMPT_SECONDS) {
            val fade = ((sequence.elapsed - DEATH_PROMPT_SECONDS) / 0.5f).coerceAtMost(1f)
            val pulse = 0.6f + 0.4f * sin(sequence.elapsed * 4f)
            painter.text(
                context.getString(R.string.death_tap_to_continue), width / 2f, height - 56f * density,
                finalRoundTitleStyle, Color.WHITE, fade * pulse
            )
        }
    }

    // ---- Frame -----------------------------------------------------------------------------

    private fun draw(engine: GameEngine, dt: Float, width: Float, height: Float) {
        beaconPhase += dt
        elapsedRealTime += dt
        particles.update(dt)
        fx.update(dt)

        val player = engine.player
        // The arena is framed in the screen below the HUD's bar: the camera centers the player
        // (and stops at the world's edges) within that, never underneath the bar.
        val barHeight = hud.barHeight
        val fieldHeight = height - barHeight
        val sequence = death
        updateLooseBalloon(dt)
        val focusX: Float
        val focusY: Float
        if (sequence != null) {
            // Real time, so the camera doesn't crawl through the slow motion.
            deathCameraTarget(engine, sequence, Gdx.graphics.deltaTime.coerceAtMost(0.1f))
            focusX = sequence.camX
            focusY = sequence.camY
            worldCamera.zoom = deathZoom(sequence.elapsed)
        } else {
            focusX = player.position.x
            focusY = player.position.y
        }
        var camX = cameraCoord(focusX, width, GameConfig.WORLD_WIDTH)
        var camY = cameraCoord(focusY, fieldHeight, GameConfig.WORLD_HEIGHT)
        if (shake > 0f && dt > 0f) {
            camX += MathUtils.random(-shake, shake)
            camY += MathUtils.random(-shake, shake)
            shake *= exp(-dt * SHAKE_DECAY)
            if (shake < 0.5f) shake = 0f
        }
        worldCamera.position.set(camX, camY - barHeight / 2f, 0f)
        worldCamera.update()
        val left = camX - width / 2f
        // The whole screen's top, bar included - what's under the bar is drawn too, just hidden.
        val top = camY - fieldHeight / 2f - barHeight
        val right = left + width
        val bottom = top + height
        viewLeft = left
        viewTop = top
        viewRight = right
        viewBottom = bottom

        painter.begin(worldCamera.combined)
        // The floor is fully opaque, so it skips blending altogether.
        painter.blending(false)
        drawFloor(left, top, right, bottom)
        painter.blending(true)
        drawWorldBorder()
        drawSafeZone(engine, left, top, right, bottom)

        // Light that sits under everything else: the zone wall and the power-up halos.
        painter.additive(true)
        drawSafeZoneGlow(engine)
        for (powerUp in engine.powerUps) {
            if (isVisible(powerUp.position.x, powerUp.position.y, powerUp.radius * 4.5f, left, top, right, bottom)) {
                drawPowerUpHalo(powerUp)
            }
        }
        painter.additive(false)

        for (powerUp in engine.powerUps) {
            // Covers the supply drop beacon's widest ring too (see drawSupplyDropBeacon).
            val extent = powerUp.radius + GameConfig.POWERUP_RADIUS * 4.6f
            if (isVisible(powerUp.position.x, powerUp.position.y, extent, left, top, right, bottom)) {
                drawPowerUp(powerUp)
            }
        }
        drawRangeIndicators(engine, left, top, right, bottom)

        // Only balloons actually on screen get drawn - with 100 bots spread over the whole
        // arena, only a handful are ever visible at once - and only those have their latex
        // simulated (see BalloonBodies).
        val swell = 1f - exp(-dt / SWELL_SECONDS)
        for (blob in engine.blobs) {
            if (blob.id >= shownRadius.size) continue
            val shown = shownRadius[blob.id]
            // Grows smoothly, but shrinks (leaking, sprinting) right away - that's already gradual.
            shownRadius[blob.id] = if (shown <= 0f || blob.radius < shown) blob.radius else shown + (blob.radius - shown) * swell
        }
        // The swallowed balloons being drawn in go under everything, so their absorber covers them.
        drawAbsorbAnimations(dt)

        bodies.beginFrame()
        for (blob in engine.blobs) {
            if (!blob.alive || !isBlobVisible(blob, left, top, right, bottom)) continue
            bodies.track(
                blob.id, blob === player, blob.position.x, blob.position.y, radiusOf(blob),
                blob.facingDirection.x, blob.facingDirection.y, blob.currentSpeed,
                blob.isThrusting, blob.isBoosting, blob.isFrozen, dt
            )
        }
        bodies.step(dt)
        if (!paused && sfxEnabled && !matchOver) {
            rubPlayer.update(bodies.rubIntensity, bodies.rubSpeed, sfxVolume)
        } else {
            rubPlayer.silence()
        }
        for (blob in engine.blobs) {
            if (!blob.alive || !isBlobVisible(blob, left, top, right, bottom)) continue
            balloons.drawShadow(stateOf(blob))
        }
        particles.draw(painter, Particles.Kind.SMOKE, painter.atlas.glow, left, top, right, bottom)
        val smokeMargin = width * 0.25f
        for (blob in engine.blobs) {
            val frozen = blob.alive && blob.isFrozen
            val thawed = !frozen && blob.id < wasFrozen.size && wasFrozen[blob.id]
            if (blob.id < wasFrozen.size) wasFrozen[blob.id] = frozen
            if (!blob.alive) continue
            // Smoke keeps being emitted a little beyond the screen edge, so a balloon flying in
            // arrives with its trail already behind it.
            if (isVisible(blob.position.x, blob.position.y, blob.radius * BalloonPainter.VISUAL_EXTENT + smokeMargin, left, top, right, bottom)) {
                balloons.emitSmoke(stateOf(blob), dt)
            }
            if (isBlobVisible(blob, left, top, right, bottom)) {
                val state = stateOf(blob)
                if (thawed) fx.thawed(state)
                balloons.emitStatusParticles(state, dt)
                balloons.drawBalloon(state)
            }
        }
        loose?.let {
            val state = looseBalloonState(it)
            balloons.emitSmoke(state, dt)
            balloons.drawShadow(state)
            balloons.drawBalloon(state)
        }
        particles.draw(painter, Particles.Kind.MIST, painter.atlas.glow, left, top, right, bottom)
        fx.drawOver(left, top, right, bottom)

        drawEffectRipples(dt, left, top, right, bottom)
        particles.draw(painter, Particles.Kind.CONFETTI, painter.atlas.white, left, top, right, bottom)

        painter.additive(true)
        for (blob in engine.blobs) {
            if (blob.alive && isBlobVisible(blob, left, top, right, bottom)) balloons.drawGlow(stateOf(blob))
        }
        particles.draw(painter, Particles.Kind.SPARK, painter.atlas.sparkle, left, top, right, bottom)
        particles.draw(painter, Particles.Kind.FLAKE, painter.atlas.snowflake, left, top, right, bottom)
        particles.draw(painter, Particles.Kind.MOTE, painter.atlas.glow, left, top, right, bottom)
        fx.drawLight(left, top, right, bottom)
        drawBolts(engine, dt, left, top, right, bottom)
        drawFlashes(dt, left, top, right, bottom)
        painter.additive(false)

        drawFloatingTexts(dt)
        painter.end()

        // Screen space, grouped by texture - atlas shapes, then text, then the overlays drawn over
        // the HUD, then their own text - so the whole HUD costs a handful of draw calls rather
        // than one per string, without changing what's layered over what.
        painter.begin(screenCamera.combined)
        drawScreenFlash(dt, width, height)
        drawDangerIndicator(engine, camX - width / 2f, camY - fieldHeight / 2f, width, fieldHeight, barHeight)
        hud.drawShapes(engine, width, dt)
        hud.drawText(dt)
        drawFinalRoundWarning(engine, width, height)
        drawCountdown(width, height, text = false)
        drawFinalRoundTransition(width, height, text = false)
        drawDeathCaption(width, height, text = false)
        drawAchievementPopups(dt, width, text = false)
        if (showFps) fpsCounter.drawBackground(painter, width, height)
        drawCountdown(width, height, text = true)
        drawFinalRoundTransition(width, height, text = true)
        drawDeathCaption(width, height, text = true)
        if (!countdownActive && !finalRoundTransitionActive && !paused) checkLiveAchievements(player)
        drawAchievementPopups(dt, width, text = true)
        if (showFps) fpsCounter.drawText(painter, width, height)
        painter.end()
    }

    private fun radiusOf(blob: Blob): Float =
        shownRadius.getOrNull(blob.id)?.takeIf { it > 0f } ?: blob.radius

    private fun stateOf(blob: Blob): BalloonPainter.State = balloonState.apply {
        val isPlayer = blob === engine?.player
        val body = bodies[blob.id]
        this.body = body
        if (body != null) {
            x = body.drawnX
            y = body.drawnY
            facingX = MathUtils.cos(body.drawnHeading)
            facingY = MathUtils.sin(body.drawnHeading)
        } else {
            x = blob.position.x
            y = blob.position.y
            facingX = blob.facingDirection.x
            facingY = blob.facingDirection.y
        }
        radius = radiusOf(blob)
        stains = this@GameRenderer.stains[blob.id]
        stainClock = beaconPhase
        charge = blob.staticCharge
        seed = blob.id * 37 + 11
        color = blob.color
        alpha = (if (blob.isInvisible) 70f / 255f else 1f) * fx.alphaFor(blob.id)
        isInvisible = blob.isInvisible
        val moving = if (blob.isInert) 0f else blob.currentSpeed
        velocityX = facingX * moving
        velocityY = facingY * moving
        exhaustPhase = blob.exhaustPhase
        isThrusting = blob.isThrusting
        isBoosting = blob.isBoosting
        isFrozen = blob.isFrozen
        isStunned = blob.isStunned
        isShielded = blob.isShielded
        isSpeedBoosted = blob.isSpeedBoosted
        // Cosmetics only ever apply to the player's own balloon - bots keep the plain look.
        sticker = if (isPlayer) selectedSticker else BalloonSticker.NONE
        cordColor = if (isPlayer) selectedCord.colorInt else BalloonCord.CLASSIC_GREY.colorInt
        exhaustStyle = if (isPlayer) selectedExhaustStyle else ExhaustStyle.CLASSIC
    }

    // The balloon with this id as it's drawn this frame, or null if it's gone or off screen - for
    // PowerUpFx, whose effects follow balloons around.
    private fun visibleState(id: Int): BalloonPainter.State? {
        val engine = engine ?: return null
        val blob = engine.blobs.getOrNull(id)?.takeIf { it.id == id } ?: engine.blobs.firstOrNull { it.id == id } ?: return null
        if (!blob.alive || !isBlobVisible(blob, viewLeft, viewTop, viewRight, viewBottom)) return null
        return stateOf(blob)
    }

    // Whether something at (x, y), `extent` across, is on screen or close enough to come into
    // view while its effect still lasts.
    private fun isNearView(x: Float, y: Float, extent: Float): Boolean =
        isVisible(x, y, extent + NEAR_VIEW_MARGIN, viewLeft, viewTop, viewRight, viewBottom)

    // The same for something stretching from (x0, y0) to (x1, y1) - a bolt.
    private fun isNearView(x0: Float, y0: Float, x1: Float, y1: Float, extent: Float): Boolean {
        val margin = extent + NEAR_VIEW_MARGIN
        return max(x0, x1) + margin >= viewLeft && min(x0, x1) - margin <= viewRight &&
            max(y0, y1) + margin >= viewTop && min(y0, y1) - margin <= viewBottom
    }

    private fun isBlobVisible(blob: Blob, left: Float, top: Float, right: Float, bottom: Float) =
        isVisible(blob.position.x, blob.position.y, blob.radius * BalloonPainter.VISUAL_EXTENT, left, top, right, bottom)

    private fun isVisible(x: Float, y: Float, extent: Float, left: Float, top: Float, right: Float, bottom: Float) =
        x + extent >= left && x - extent <= right && y + extent >= top && y - extent <= bottom

    private fun cameraCoord(playerCoord: Float, viewportSize: Float, worldSize: Float): Float {
        val halfViewport = viewportSize / 2f
        if (worldSize <= viewportSize) return worldSize / 2f
        return playerCoord.coerceIn(halfViewport, worldSize - halfViewport)
    }

    // Checkerboard tiles give the arena a visible floor and double as a scale reference while
    // moving. Only the cells actually on screen are drawn. The screen's vignette is baked into
    // the tiles' corner colors (see Painter.vignetteDarkness) rather than drawn as a separate
    // darkening layer over the whole screen - the arena reads as lit from the middle at no
    // extra cost per pixel.
    private fun drawFloor(left: Float, top: Float, right: Float, bottom: Float) {
        val startCol = (left.coerceAtLeast(0f) / FLOOR_CELL).toInt()
        val endCol = (right.coerceAtMost(GameConfig.WORLD_WIDTH) / FLOOR_CELL).toInt()
        val startRow = (top.coerceAtLeast(0f) / FLOOR_CELL).toInt()
        val endRow = (bottom.coerceAtMost(GameConfig.WORLD_HEIGHT) / FLOOR_CELL).toInt()
        val centerX = (left + right) / 2f
        val centerY = (top + bottom) / 2f
        val halfDiagonal = hypot(right - left, bottom - top) / 2f
        fun shade(color: Int, x: Float, y: Float): Float {
            val light = 1f - Painter.vignetteDarkness(hypot(x - centerX, y - centerY) / halfDiagonal)
            return Painter.packedColor(scaleRgb(color, light))
        }
        for (row in startRow..endRow) {
            for (col in startCol..endCol) {
                val color = if ((row + col) % 2 == 0) FLOOR_COLOR_A else FLOOR_COLOR_B
                val x0 = col * FLOOR_CELL
                val y0 = row * FLOOR_CELL
                val x1 = min(x0 + FLOOR_CELL, GameConfig.WORLD_WIDTH)
                val y1 = min(y0 + FLOOR_CELL, GameConfig.WORLD_HEIGHT)
                if (x1 <= x0 || y1 <= y0) continue
                painter.shadedRect(
                    x0, y0, x1 - x0, y1 - y0,
                    shade(color, x0, y0), shade(color, x1, y0), shade(color, x1, y1), shade(color, x0, y1)
                )
            }
        }
    }

    private fun scaleRgb(color: Int, factor: Float): Int = Color.rgb(
        (Color.red(color) * factor).toInt(),
        (Color.green(color) * factor).toInt(),
        (Color.blue(color) * factor).toInt()
    )

    private fun drawWorldBorder() {
        painter.color(BORDER_COLOR)
        painter.rectStroke(0f, 0f, GameConfig.WORLD_WIDTH, GameConfig.WORLD_HEIGHT, 24f)
    }

    private fun drawSafeZone(engine: GameEngine, left: Float, top: Float, right: Float, bottom: Float) {
        val cx = engine.safeZoneCenterX
        val cy = engine.safeZoneCenterY
        val r = engine.safeZoneRadius
        // Dim everything outside the shrinking safe circle: a band from the zone edge out to the
        // farthest screen corner, so it covers exactly what the old clip-out covered.
        val farthest = max(
            max(hypot(left - cx, top - cy), hypot(right - cx, top - cy)),
            max(hypot(left - cx, bottom - cy), hypot(right - cx, bottom - cy))
        ) + 8f
        painter.ring(cx, cy, r, farthest, SAFE_ZONE_FILL_COLOR, 1f, SAFE_ZONE_FILL_COLOR, 1f)
        // A faint red haze creeping in just inside the edge, so the wall reads from a distance.
        painter.ring(cx, cy, r - 110f, r, SAFE_ZONE_EDGE_COLOR, 0f, SAFE_ZONE_EDGE_COLOR, 0.22f)
        painter.color(SAFE_ZONE_EDGE_COLOR)
        painter.circleStroke(cx, cy, r, 6f)
        // While holding, telegraph where the zone is about to shrink to next.
        if (engine.isZoneHolding) {
            painter.color(NEXT_ZONE_COLOR)
            painter.circleStroke(cx, cy, engine.nextSafeZoneRadius, 4f, dashed = true)
        }
    }

    // The zone's wall glows, pulsing gently - additive, so it lights up whatever it passes over.
    private fun drawSafeZoneGlow(engine: GameEngine) {
        val cx = engine.safeZoneCenterX
        val cy = engine.safeZoneCenterY
        val r = engine.safeZoneRadius
        val pulse = 0.3f + 0.12f * sin(elapsedRealTime * 3.2f)
        painter.ring(cx, cy, r - 34f, r, SAFE_ZONE_GLOW_COLOR, 0f, SAFE_ZONE_GLOW_COLOR, pulse)
        painter.ring(cx, cy, r, r + 34f, SAFE_ZONE_GLOW_COLOR, pulse, SAFE_ZONE_GLOW_COLOR, 0f)
    }

    // Each power-up on its own beat, so a field of them doesn't pulse in lockstep.
    private fun powerUpSeed(powerUp: PowerUp): Float = powerUp.position.x * 0.013f + powerUp.position.y * 0.007f

    // A power-up is nothing but its icon, big and glowing like a neon sign, each one moving its
    // own way - the shape and the motion tell them apart at a glance, the color only helps.
    // Where it is and how it's drawn this frame, for the icon and the light under it alike.
    private class IconPose {
        var x = 0f
        var y = 0f
        var size = 0f
        var rotation = 0f
        var alpha = 1f
        // Fading copies trailing behind it (SPEED, SPEED_UP): their offset step, and how many.
        var trailX = 0f
        var trailY = 0f
        var trails = 0
    }

    private val iconPose = IconPose()

    private fun posePowerUp(powerUp: PowerUp): IconPose = iconPose.apply {
        val t = beaconPhase
        val seed = powerUpSeed(powerUp)
        val base = powerUp.radius * POWERUP_ICON_SCALE
        x = powerUp.position.x
        y = powerUp.position.y
        size = base
        rotation = 0f
        alpha = 1f
        trails = 0
        when (powerUp.type) {
            // The chevrons keep rushing forward and starting over, streaking.
            PowerUpType.SPEED -> {
                val cycle = ((t * 1.6f + seed) % 1f + 1f) % 1f
                x += base * (cycle - 0.5f) * 0.35f
                alpha = 1f - 0.5f * cycle * cycle
                trailX = -base * 0.14f
                trailY = 0f
                trails = 3
            }
            // Breathing in and out, like a balloon being blown up.
            PowerUpType.GROWTH -> size = base * (1f + 0.2f * sin(t * 3.2f + seed))
            // Fading away and flickering back.
            PowerUpType.INVISIBILITY -> {
                val fade = 0.5f + 0.5f * sin(t * 2.2f + seed)
                val flicker = if (sin(t * 31f + seed * 7f) > 0.6f) 0.6f else 1f
                alpha = (0.15f + 0.85f * fade) * flicker
            }
            // Turning slowly, a glint sweeping across it (see drawPowerUpLight).
            PowerUpType.SHIELD -> rotation = (t * 25f + seed * 50f) % 360f
            // Kicking outward in sharp beats and easing back.
            PowerUpType.REPEL -> {
                val beat = ((t * 1.3f + seed) % 1f + 1f) % 1f
                size = base * (1f + 0.35f * exp(-beat * 6f))
            }
            // A snowflake drifting round.
            PowerUpType.FREEZE -> rotation = (t * 30f + seed * 40f) % 360f
            // Swinging like a pendulum from a point above it.
            PowerUpType.HOOK -> {
                val swing = 28f * sin(t * 2.6f + seed)
                rotation = swing
                val pivot = base * 0.45f
                val a = swing * MathUtils.degreesToRadians
                x += -MathUtils.sin(a) * pivot
                y += pivot - MathUtils.cos(a) * pivot
            }
            // The chevrons climbing up and starting over.
            PowerUpType.SPEED_UP -> {
                val cycle = ((t * 1.2f + seed) % 1f + 1f) % 1f
                y -= base * (cycle - 0.5f) * 0.35f
                alpha = 1f - 0.5f * cycle * cycle
                trailX = 0f
                trailY = base * 0.14f
                trails = 3
            }
            // Spinning round and round.
            PowerUpType.AGILITY_UP -> rotation = -((t * 220f + seed * 60f) % 360f)
            // Jolting about, crackling.
            PowerUpType.POTENCY_UP -> {
                val tick = (t * 14f).toInt()
                val jolt = MathUtils.sin(tick * 12.9898f + seed) * 43758.545f
                val r = jolt - kotlin.math.floor(jolt)
                x += (r - 0.5f) * base * 0.1f
                y += (((r * 7.3f) % 1f) - 0.5f) * base * 0.1f
                rotation = (r - 0.5f) * 16f
                alpha = if (r > 0.85f) 0.55f else 1f
            }
        }
    }

    // The light under a power-up, additive: a soft halo in its color that follows the icon, and
    // the type's own extras - frost glints, sparks, the shield's sweep.
    private fun drawPowerUpHalo(powerUp: PowerUp) {
        val color = powerUpColor(powerUp.type)
        val pose = posePowerUp(powerUp)
        val seed = powerUpSeed(powerUp)
        val t = beaconPhase
        painter.color(color, 0.42f * pose.alpha)
        painter.glow(pose.x, pose.y, pose.size * 1.25f)
        painter.color(color, 0.55f * pose.alpha)
        painter.glow(pose.x, pose.y, pose.size * 0.7f)
        when (powerUp.type) {
            PowerUpType.FREEZE, PowerUpType.POTENCY_UP -> {
                // Glints winking on and off around it.
                val count = 4
                for (i in 0 until count) {
                    val phase = ((t * (if (powerUp.type == PowerUpType.FREEZE) 0.9f else 2.4f) + i / count.toFloat() + seed) % 1f + 1f) % 1f
                    val a = i * 2.39996f + seed * 3f + (t * 0.3f).toInt() * 1.7f
                    val d = pose.size * (0.45f + 0.15f * ((i * 0.37f + seed) % 1f))
                    val glint = sin(phase * MathUtils.PI)
                    val sparkleSize = pose.size * 0.32f * glint
                    painter.color(if (powerUp.type == PowerUpType.FREEZE) Color.WHITE else color, glint)
                    painter.region(painter.atlas.sparkle, pose.x + MathUtils.cos(a) * d, pose.y + MathUtils.sin(a) * d, sparkleSize, sparkleSize, phase * 90f)
                }
            }
            PowerUpType.SHIELD -> {
                // A bright band sweeping across the hexagon now and then.
                val sweep = ((t * 0.7f + seed) % 1.6f + 1.6f) % 1.6f
                if (sweep < 1f) {
                    val offset = (sweep - 0.5f) * pose.size * 0.9f
                    painter.color(Color.WHITE, 0.5f * sin(sweep * MathUtils.PI))
                    painter.glowEllipse(pose.x + offset, pose.y - offset, pose.size * 0.14f, pose.size * 0.4f)
                }
            }
            else -> Unit
        }
    }

    // The icon itself, in its fluorescent color (a touch toward white, like a lit tube), over a
    // soft dark drop shadow that keeps it legible on the bright zone edge and the floor alike.
    private fun drawPowerUp(powerUp: PowerUp) {
        if (powerUp.type == PowerUpType.SHIELD) drawSupplyDropBeacon(powerUp.position.x, powerUp.position.y)
        val color = powerUpColor(powerUp.type)
        val pose = posePowerUp(powerUp)
        val icon = painter.atlas.gameIcons[powerUp.type.ordinal]
        for (i in pose.trails downTo 1) {
            painter.color(color, pose.alpha * 0.35f / i)
            painter.region(icon, pose.x + pose.trailX * i, pose.y + pose.trailY * i, pose.size, pose.size, pose.rotation)
        }
        val shadow = pose.size * 0.05f
        painter.color(Color.BLACK, 0.5f * pose.alpha)
        painter.region(icon, pose.x + shadow, pose.y + shadow, pose.size, pose.size, pose.rotation)
        painter.color(BalloonPainter.mix(color, Color.WHITE, 0.2f), pose.alpha)
        painter.region(icon, pose.x, pose.y, pose.size, pose.size, pose.rotation)
    }

    // A rare supply drop (always SHIELD) is telegraphed with pulsing outward rings.
    private fun drawSupplyDropBeacon(cx: Float, cy: Float) {
        val cyclePhase = (beaconPhase % 1.2f) / 1.2f
        val ringRadius = GameConfig.POWERUP_RADIUS * (1.6f + cyclePhase * 3f)
        painter.color(SUPPLY_BEACON_COLOR, (1f - cyclePhase) * 180f / 255f)
        painter.circleStroke(cx, cy, ringRadius, 4f)
    }

    // What the player's carried REPEL/FREEZE/HOOK and a full static charge would reach if used
    // right now - only ever drawn for the player, so they can aim it: a faint, slowly turning
    // dashed ring at the exact range the effect uses (see GameEngine.itemRange/
    // staticDischargeRange), with a reticle on every balloon it would catch. Kept subtle so it
    // informs without pulling the eye off the action: the ring only firms up a little while
    // something is actually in reach.
    private fun drawRangeIndicators(engine: GameEngine, left: Float, top: Float, right: Float, bottom: Float) {
        val player = engine.player
        if (!player.alive || countdownActive || matchOver) return
        val item = player.carriedItem
        val itemRange = if (item != null) engine.itemRange(player, item) else 0f
        if (itemRange <= 0f && !player.isFullyCharged) return
        painter.additive(true)
        if (item != null && itemRange > 0f) {
            val color = powerUpColor(item)
            var inReach = false
            if (item == PowerUpType.HOOK) {
                engine.hookTarget(player)?.let {
                    if (!it.isInvisible) {
                        drawTargetMark(it, color)
                        inReach = true
                    }
                }
            } else {
                for (blob in engine.blobs) {
                    if (blob === player || !blob.alive || blob.isInvisible) continue
                    if (!isBlobVisible(blob, left, top, right, bottom)) continue
                    if (engine.isInReach(player, blob, itemRange)) {
                        drawTargetMark(blob, color)
                        inReach = true
                    }
                }
            }
            drawRangeRing(player, itemRange, color, 1f, inReach)
        }
        if (player.isFullyCharged) {
            val target = engine.staticDischargeTarget(player)
            val visibleTarget = target != null && !target.isInvisible
            drawRangeRing(player, engine.staticDischargeRange(player), STATIC_COLOR, -1f, visibleTarget)
            if (target != null && visibleTarget) {
                drawTargetMark(target, STATIC_COLOR)
                drawChargeGuide(player, target)
            }
        }
        painter.additive(false)
    }

    private fun drawRangeRing(player: Blob, range: Float, color: Int, spin: Float, inReach: Boolean) {
        val x = player.position.x
        val y = player.position.y
        val emphasis = if (inReach) 1f else RANGE_IDLE_EMPHASIS
        val pulse = 0.85f + 0.15f * sin(elapsedRealTime * 3f)
        painter.ring(x, y, range - 28f, range, color, 0f, color, 0.06f * pulse * emphasis)
        painter.color(color, 0.32f * pulse * emphasis)
        painter.circleStroke(x, y, range, 2.5f, dashed = true, startAngle = spin * elapsedRealTime * 0.3f)
    }

    // A reticle closing in on a balloon the item would catch: a counter-turning dashed ring and
    // four little arrowheads pointing at it.
    private fun drawTargetMark(blob: Blob, color: Int) {
        val x = blob.position.x
        val y = blob.position.y
        val pulse = 0.5f + 0.5f * sin(elapsedRealTime * 5f)
        val r = blob.radius * 1.15f + 8f + 3f * pulse
        painter.color(color, 0.1f + 0.06f * pulse)
        painter.glow(x, y, blob.radius * 1.5f)
        painter.color(color, 0.5f)
        painter.circleStroke(x, y, r, 2f, dashed = true, startAngle = -elapsedRealTime * 1.2f)
        painter.color(color, 0.45f)
        for (i in 0 until 4) {
            val angle = elapsedRealTime * 1.2f + i * MathUtils.HALF_PI
            val c = MathUtils.cos(angle)
            val sn = MathUtils.sin(angle)
            painter.triangle(x + c * (r + 16f), y + sn * (r + 16f), x + c * (r + 5f), y + sn * (r + 5f), 10f)
        }
    }

    // Little sparks of current flowing from the player toward the balloon its discharge would
    // strike first.
    private fun drawChargeGuide(player: Blob, target: Blob) {
        val dx = target.position.x - player.position.x
        val dy = target.position.y - player.position.y
        val length = hypot(dx, dy)
        if (length < 1f) return
        val ux = dx / length
        val uy = dy / length
        val start = player.radius
        val end = length - target.radius
        if (end <= start) return
        val dots = ((end - start) / 40f).toInt().coerceIn(2, 20)
        val flow = (elapsedRealTime * 1.8f) % 1f
        for (i in 0 until dots) {
            val t = (i + flow) / dots
            val d = start + (end - start) * t
            painter.color(STATIC_COLOR, 0.3f * sin(t * MathUtils.PI))
            painter.glow(player.position.x + ux * d, player.position.y + uy * d, 7f)
        }
    }

    // Each bolt is a jagged line of light from balloon to balloon, re-struck in a new shape
    // many times a second as it flickers out, with a few forks branching off it: a wide violet
    // glow, a blue body and a white-hot core, all additive.
    private fun drawBolts(engine: GameEngine, dt: Float, left: Float, top: Float, right: Float, bottom: Float) {
        val iterator = bolts.iterator()
        while (iterator.hasNext()) {
            val bolt = iterator.next()
            bolt.ttl -= dt
            if (bolt.ttl <= 0f) {
                iterator.remove()
                continue
            }
            followBoltEnds(engine, bolt)
            if (max(bolt.fromX, bolt.toX) + BOLT_MARGIN < left || min(bolt.fromX, bolt.toX) - BOLT_MARGIN > right ||
                max(bolt.fromY, bolt.toY) + BOLT_MARGIN < top || min(bolt.fromY, bolt.toY) - BOLT_MARGIN > bottom
            ) continue
            val age = bolt.maxTtl - bolt.ttl
            val progress = age / bolt.maxTtl
            boltRandom.setSeed(bolt.seed * 1_000_003L + (age * BOLT_RESTRIKE_RATE).toInt())
            // Full strength for the first instant, then flickering as it dies.
            val flicker = if (progress < 0.18f) 1f else 0.35f + 0.65f * boltRandom.nextFloat()
            val alpha = (1f - progress).pow(0.6f) * flicker

            var x0 = bolt.fromX
            var y0 = bolt.fromY
            var x1 = bolt.toX
            var y1 = bolt.toY
            if (bolt.fromId >= 0) {
                // From surface to surface, not center to center.
                val from = engine.blobs.firstOrNull { it.id == bolt.fromId }
                val to = engine.blobs.firstOrNull { it.id == bolt.toId }
                val dx = x1 - x0
                val dy = y1 - y0
                val length = hypot(dx, dy)
                if (length > 1f) {
                    // A shielded balloon passes the bolt on from its shield, not from inside it.
                    val fromRadius = (from?.radius ?: 0f) * (if (from?.isShielded == true) 1.2f else 0.85f)
                    val toRadius = (to?.radius ?: 0f) * (if (bolt.blocked) 1.2f else 0.85f)
                    if (fromRadius + toRadius < length) {
                        x0 += dx / length * fromRadius
                        y0 += dy / length * fromRadius
                        x1 -= dx / length * toRadius
                        y1 -= dy / length * toRadius
                    }
                }
            }
            val count = jaggedPath(x0, y0, x1, y1, 0.16f)
            strokeBolt(count, bolt.width, alpha)
            painter.color(STATIC_COLOR, 0.5f * alpha)
            painter.glow(x0, y0, bolt.width * 3f)
            painter.color(Color.WHITE, 0.6f * alpha)
            painter.glow(x1, y1, bolt.width * 3.5f)

            // Forks: short side branches leaving the bolt at a slant, toward the target.
            if (bolt.fromId >= 0) {
                // Forks reuse the path buffer, so the main bolt's points are kept aside first.
                System.arraycopy(boltX, 0, boltMainX, 0, count)
                System.arraycopy(boltY, 0, boltMainY, 0, count)
                val length = hypot(x1 - x0, y1 - y0)
                repeat(BOLT_FORKS) {
                    val at = 1 + boltRandom.nextInt((count - 2).coerceAtLeast(1))
                    val baseAngle = MathUtils.atan2(y1 - y0, x1 - x0)
                    val angle = baseAngle + (if (boltRandom.nextBoolean()) 1f else -1f) * (0.4f + boltRandom.nextFloat() * 0.6f)
                    val reach = length * (0.12f + boltRandom.nextFloat() * 0.2f)
                    val sx = boltMainX[at]
                    val sy = boltMainY[at]
                    val forkCount = jaggedPath(sx, sy, sx + MathUtils.cos(angle) * reach, sy + MathUtils.sin(angle) * reach, 0.25f)
                    strokeBolt(forkCount, bolt.width * 0.5f, alpha * 0.8f)
                }
            }
        }
    }

    // Keeps a bolt's ends on the balloons it joins while they move, and where they were last
    // seen if one is gone.
    private fun followBoltEnds(engine: GameEngine, bolt: Bolt) {
        if (bolt.fromId < 0) return
        engine.blobs.firstOrNull { it.id == bolt.fromId && it.alive }?.let {
            val body = bodies[it.id]
            bolt.fromX = body?.drawnX ?: it.position.x
            bolt.fromY = body?.drawnY ?: it.position.y
        }
        engine.blobs.firstOrNull { it.id == bolt.toId && it.alive }?.let {
            val body = bodies[it.id]
            bolt.toX = body?.drawnX ?: it.position.x
            bolt.toY = body?.drawnY ?: it.position.y
        }
    }

    // Fills boltX/boltY with a lightning-shaped path from (x0, y0) to (x1, y1): a random walk
    // sideways of the straight line, pinned at both ends, `roughness` times its length at most.
    // Returns how many points it has.
    private fun jaggedPath(x0: Float, y0: Float, x1: Float, y1: Float, roughness: Float): Int {
        val dx = x1 - x0
        val dy = y1 - y0
        val length = hypot(dx, dy)
        val count = ((length / BOLT_SEGMENT_LENGTH).toInt() + 1).coerceIn(3, MAX_BOLT_POINTS)
        val nx = if (length > 0f) -dy / length else 0f
        val ny = if (length > 0f) dx / length else 0f
        val amplitude = length * roughness
        var walk = 0f
        for (i in 0 until count) {
            val t = i / (count - 1).toFloat()
            walk = (walk + (boltRandom.nextFloat() - 0.5f) * amplitude * 0.9f).coerceIn(-amplitude, amplitude)
            // Pinned at both ends, free to wander in the middle.
            val offset = walk * sin(t * MathUtils.PI)
            boltX[i] = x0 + dx * t + nx * offset
            boltY[i] = y0 + dy * t + ny * offset
        }
        return count
    }

    private fun strokeBolt(count: Int, width: Float, alpha: Float) {
        painter.color(STATIC_GLOW_COLOR, 0.32f * alpha)
        for (i in 1 until count) painter.line(boltX[i - 1], boltY[i - 1], boltX[i], boltY[i], width * 4.5f)
        painter.color(STATIC_COLOR, 0.85f * alpha)
        for (i in 1 until count) painter.line(boltX[i - 1], boltY[i - 1], boltX[i], boltY[i], width * 1.5f)
        painter.color(Color.WHITE, alpha)
        for (i in 1 until count) painter.line(boltX[i - 1], boltY[i - 1], boltX[i], boltY[i], width * 0.55f)
    }

    // The instant a bolt strikes nearby, the whole screen lights up with it.
    private fun drawScreenFlash(dt: Float, width: Float, height: Float) {
        if (screenFlash <= 0f) return
        painter.additive(true)
        painter.color(STATIC_FLASH_COLOR, screenFlash)
        painter.rect(0f, 0f, width, height)
        painter.additive(false)
        screenFlash = max(0f, screenFlash - dt * SCREEN_FLASH_FADE)
    }

    private fun drawAbsorbAnimations(dt: Float) {
        val iterator = absorbAnims.iterator()
        while (iterator.hasNext()) {
            val anim = iterator.next()
            anim.elapsed += dt
            val progress = (anim.elapsed / anim.duration).coerceIn(0f, 1f)
            if (progress >= 1f) {
                iterator.remove()
                continue
            }
            // Sucked toward the absorber's (moving) center, drawn under it so it disappears into
            // it, shrinking as it goes and stretched along the pull like something squeezed
            // through a gap.
            val eased = progress * progress * (3f - 2f * progress)
            val tx = anim.absorber.position.x
            val ty = anim.absorber.position.y
            val x = anim.startX + (tx - anim.startX) * eased
            val y = anim.startY + (ty - anim.startY) * eased
            val radius = (anim.startRadius * (1f - 0.75f * eased)).coerceAtLeast(0f)
            val pullAngle = MathUtils.atan2(ty - anim.startY, tx - anim.startX) * MathUtils.radiansToDegrees
            val stretch = 1f + 0.6f * sin(progress * MathUtils.PI)
            painter.color(anim.color, 1f - progress * progress)
            val side = radius * Atlas.DISC_SPRITE_SCALE
            painter.region(painter.atlas.disc, x, y, side * stretch, side / stretch, pullAngle)
        }
    }

    private fun drawEffectRipples(dt: Float, left: Float, top: Float, right: Float, bottom: Float) {
        val iterator = effectRipples.iterator()
        while (iterator.hasNext()) {
            val ripple = iterator.next()
            ripple.ttl -= dt
            if (ripple.ttl <= 0f) {
                iterator.remove()
                continue
            }
            if (!isVisible(ripple.x, ripple.y, ripple.maxRadius, left, top, right, bottom)) continue
            val progress = 1f - (ripple.ttl / ripple.maxTtl)
            val radiusProgress = if (ripple.inward) 1f - progress else progress
            painter.color(ripple.ringColor, 1f - progress)
            painter.circleStroke(ripple.x, ripple.y, ripple.maxRadius * radiusProgress, 6f)
        }
    }

    private fun drawFlashes(dt: Float, left: Float, top: Float, right: Float, bottom: Float) {
        val iterator = flashes.iterator()
        while (iterator.hasNext()) {
            val flash = iterator.next()
            flash.ttl -= dt
            if (flash.ttl <= 0f) {
                iterator.remove()
                continue
            }
            if (!isVisible(flash.x, flash.y, flash.radius, left, top, right, bottom)) continue
            val progress = 1f - flash.ttl / flash.maxTtl
            painter.color(flash.color, 0.7f * (1f - progress))
            painter.glow(flash.x, flash.y, flash.radius * (0.6f + 0.4f * progress))
        }
    }

    private fun drawFloatingTexts(dt: Float) {
        val iterator = floatingTexts.iterator()
        while (iterator.hasNext()) {
            val text = iterator.next()
            text.ttl -= dt
            if (text.ttl <= 0f) {
                iterator.remove()
                continue
            }
            text.y -= 30f * dt
            val alpha = (text.ttl / text.maxTtl).coerceIn(0f, 1f)
            // A soft dark drop behind the text keeps it readable over bright balloons.
            painter.text(text.text, text.x + 2f, text.y + 2f, FLOATING_TEXT_STYLE, Color.BLACK, alpha * 0.5f)
            painter.text(text.text, text.x, text.y, FLOATING_TEXT_STYLE, text.color, alpha)
        }
    }

    // Off-screen pointer to the nearest threat (or prey, if no threat) within awareness range,
    // pinned to the edge of the arena's part of the screen: `height` tall from `screenTop` down,
    // showing the world from (offsetLeft, offsetTop).
    private fun drawDangerIndicator(engine: GameEngine, offsetLeft: Float, offsetTop: Float, width: Float, height: Float, screenTop: Float) {
        val player = engine.player
        var threat: Blob? = null
        var threatDistance = Float.MAX_VALUE
        var prey: Blob? = null
        var preyDistance = Float.MAX_VALUE
        for (blob in engine.blobs) {
            if (blob === player || !blob.alive || blob.isInvisible) continue
            val distance = player.position.distanceTo(blob.position)
            if (distance > GameConfig.AWARENESS_RADIUS) continue
            if (blob.radius / player.radius >= GameConfig.ABSORB_RATIO && distance < threatDistance) {
                threat = blob
                threatDistance = distance
            } else if (player.radius / blob.radius >= GameConfig.ABSORB_RATIO && distance < preyDistance) {
                prey = blob
                preyDistance = distance
            }
        }

        val target = threat ?: prey ?: return
        val margin = 60f
        val screenX = target.position.x - offsetLeft
        val screenY = target.position.y - offsetTop
        if (screenX in -margin..(width + margin) && screenY in -margin..(height + margin)) return

        val dirX = target.position.x - player.position.x
        val dirY = target.position.y - player.position.y
        val length = hypot(dirX, dirY)
        if (length < 0.001f) return
        val ndx = dirX / length
        val ndy = dirY / length
        val halfW = width / 2f - margin
        val halfH = height / 2f - margin
        val tx = if (ndx != 0f) halfW / abs(ndx) else Float.MAX_VALUE
        val ty = if (ndy != 0f) halfH / abs(ndy) else Float.MAX_VALUE
        val t = min(tx, ty)
        val px = width / 2f + ndx * t
        val py = screenTop + height / 2f + ndy * t
        val color = if (target === threat) THREAT_COLOR else PREY_COLOR

        // Same arrow as before (tip 18px ahead of center, 28px base 14px behind it), with a
        // pulsing glow so it catches the eye at the edge of the screen.
        painter.additive(true)
        painter.color(color, 0.35f + 0.15f * sin(elapsedRealTime * 8f))
        painter.glow(px, py, 34f)
        painter.additive(false)
        painter.color(color)
        painter.triangle(px - ndx * 14f, py - ndy * 14f, px + ndx * 18f, py + ndy * 18f, 28f)
    }

    // The middle of the arena's part of the screen, below the HUD's bar - where the player is.
    private fun fieldCenterY(height: Float): Float = hud.barHeight + (height - hud.barHeight) / 2f

    // Each popup on a dark chip with a soft golden glow behind it (text = false), then the popups
    // themselves, which is also where they age and expire (text = true). They sit just under the
    // HUD, one under the other.
    private fun drawAchievementPopups(dt: Float, width: Float, text: Boolean) {
        val d = density
        val top = hud.bottom + 14f * d
        if (!text) {
            achievementPopups.forEachIndexed { row, popup ->
                val alpha = popupAlpha(popup)
                val textWidth = painter.measure(popup.text, achievementStyle)
                val cy = top + row * ACHIEVEMENT_ROW * d + ACHIEVEMENT_CHIP_HEIGHT * d / 2f
                painter.additive(true)
                painter.color(ACHIEVEMENT_COLOR, 0.22f * alpha)
                painter.region(painter.atlas.glow, width / 2f, cy, textWidth + 90f * d, 46f * d)
                painter.additive(false)
                painter.color(HUD_PANEL_COLOR, 0.7f * alpha)
                painter.roundedRect(width / 2f - textWidth / 2f - 14f * d, cy - ACHIEVEMENT_CHIP_HEIGHT * d / 2f, textWidth + 28f * d, ACHIEVEMENT_CHIP_HEIGHT * d, 8f * d)
            }
            return
        }
        val iterator = achievementPopups.iterator()
        var row = 0
        while (iterator.hasNext()) {
            val popup = iterator.next()
            popup.ttl -= dt
            if (popup.ttl <= 0f) {
                iterator.remove()
                continue
            }
            val cy = top + row * ACHIEVEMENT_ROW * d + ACHIEVEMENT_CHIP_HEIGHT * d / 2f
            painter.text(popup.text, width / 2f, cy + achievementStyle.size * 0.35f, achievementStyle, ACHIEVEMENT_COLOR, popupAlpha(popup))
            row++
        }
    }

    // Holds steady, then fades out over its last half second.
    private fun popupAlpha(popup: AchievementPopup): Float = (popup.ttl / 0.5f).coerceIn(0f, 1f)

    // The dimmed backdrop (text = false), then the number itself (text = true).
    private fun drawCountdown(width: Float, height: Float, text: Boolean) {
        if (!countdownActive) return
        if (!text) {
            painter.color(Color.argb(120, 0, 0, 0))
            painter.rect(0f, 0f, width, height)
            painter.additive(true)
            painter.color(Color.WHITE, 0.18f)
            painter.glow(width / 2f, fieldCenterY(height), 84f * density)
            painter.additive(false)
            return
        }
        val secondsLeft = ceil(countdownRemaining).toInt().coerceAtLeast(1)
        // Each number punches in and settles, rather than just swapping.
        val intoSecond = 1f - (countdownRemaining - (secondsLeft - 1))
        val punch = 1f + 0.35f * (1f - intoSecond.coerceIn(0f, 1f) / 0.25f).coerceAtLeast(0f)
        painter.text(secondsLeft.toString(), width / 2f, fieldCenterY(height) + countdownStyle.size * 0.35f, countdownStyle, Color.WHITE, 1f, punch)
    }

    // Cinematic cut into the final round: a quick white flash with the title card scaling in.
    private fun drawFinalRoundTransition(width: Float, height: Float, text: Boolean) {
        if (!finalRoundTransitionActive) return
        val scale = 0.6f + 0.4f * (finalRoundTransitionElapsed / 0.4f).coerceIn(0f, 1f)
        if (text) {
            painter.text(finalRoundTitle, width / 2f, fieldCenterY(height), finalRoundTitleStyle, SAFE_ZONE_EDGE_COLOR, 1f, scale)
            return
        }
        painter.color(Color.argb(170, 40, 0, 0))
        painter.rect(0f, 0f, width, height)
        val flashAlpha = (1f - finalRoundTransitionElapsed / 0.2f).coerceIn(0f, 1f)
        if (flashAlpha > 0f) {
            painter.color(Color.WHITE, flashAlpha)
            painter.rect(0f, 0f, width, height)
        }
        painter.additive(true)
        painter.color(SAFE_ZONE_EDGE_COLOR, 0.35f)
        painter.region(painter.atlas.glow, width / 2f, fieldCenterY(height) - 8f * density, width * 1.1f, 100f * density)
        painter.additive(false)
    }

    // The advance warning: still normal, playable gameplay underneath, with a pulsing heads-up
    // and countdown over it for the last few seconds before the final round triggers - with a
    // dark drop behind both, since there's no panel under them.
    private fun drawFinalRoundWarning(engine: GameEngine, width: Float, height: Float) {
        if (countdownActive || finalRoundTransitionActive) return
        val secondsRemaining = engine.secondsUntilFinalRound
        if (secondsRemaining <= 0f || secondsRemaining > GameConfig.FINAL_ROUND_WARNING_SECONDS) return
        val secondsLeft = ceil(secondsRemaining).toInt().coerceAtLeast(1)
        val fractionIntoSecond = ceil(secondsRemaining) - secondsRemaining
        val punch = 1.3f - 0.3f * fractionIntoSecond.coerceIn(0f, 1f)
        val d = density
        val titleY = fieldCenterY(height) - 50f * d
        val countY = fieldCenterY(height) - 20f * d
        val shadow = 1.5f * d
        painter.text(finalRoundWarning, width / 2f + shadow, titleY + shadow, finalRoundWarningStyle, Color.BLACK, 0.6f)
        painter.text(finalRoundWarning, width / 2f, titleY, finalRoundWarningStyle, SAFE_ZONE_EDGE_COLOR)
        painter.text(secondsLeft.toString(), width / 2f + shadow, countY + shadow, finalRoundCountdownStyle, Color.BLACK, 0.6f, punch)
        painter.text(secondsLeft.toString(), width / 2f, countY, finalRoundCountdownStyle, ACCENT_COLOR, 1f, punch)
    }

    // ---- Non-drawing logic, unchanged from the old GameView --------------------------------

    private fun blobLabel(id: Int): String = if (id == 0) {
        context.getString(R.string.game_you_label)
    } else {
        botNames.getOrElse(id - 1) { context.getString(R.string.game_bot_label_format, id) }
    }

    private fun showPopup(text: String) {
        achievementPopups.add(AchievementPopup(text, 3f))
    }

    // Unlocks are idempotent, so every call site fires unconditionally. Every brand-new unlock
    // also pays out a small one-time Helium bonus.
    private fun unlockAchievement(achievement: Achievement) {
        if (Achievements.unlock(context, achievement)) {
            Wallet.add(context, HeliumRewards.ACHIEVEMENT_UNLOCK_BONUS)
            showPopup(context.getString(R.string.achievement_unlocked_format, context.getString(achievement.titleResId)))
        }
    }

    private fun checkLiveRecord(type: RecordType, value: Int) {
        if (PersonalRecords.tryBeat(context, type, value) && announcedRecordsThisMatch.add(type)) {
            showPopup(
                context.getString(
                    R.string.record_broken_format,
                    context.getString(type.titleResId),
                    PersonalRecords.formatValue(context, type, value)
                )
            )
        }
    }

    private fun checkLiveAchievements(player: Blob) {
        if (!maxSizeAchievementChecked && player.radius >= GameConfig.MAX_RADIUS) {
            maxSizeAchievementChecked = true
            unlockAchievement(Achievement.MAX_SIZE)
        }
        if (!maxBoostAchievementChecked && player.isBoostAtMaxPower) {
            maxBoostAchievementChecked = true
            unlockAchievement(Achievement.MAX_BOOST)
        }
        if (RecordType.SIZE !in announcedRecordsThisMatch) {
            matchPeakSize = maxOf(matchPeakSize, player.radius.toInt())
            checkLiveRecord(RecordType.SIZE, matchPeakSize)
        }
    }

    private fun checkBoostAvailability(engine: GameEngine) {
        // Sprint works everywhere, any time - only dim the button once there's truly nothing
        // left to burn without dying.
        val player = engine.player
        val available = player.alive && player.radius > GameConfig.ZONE_DEATH_RADIUS + 0.5f
        if (available != lastBoostAvailable) {
            lastBoostAvailable = available
            view.post { view.callback?.onBoostAvailabilityChanged(available) }
        }
    }

    private fun checkCarriedItemAvailability(engine: GameEngine) {
        val player = engine.player
        val type = if (player.alive) player.carriedItem else null
        if (type != lastCarriedItemType) {
            lastCarriedItemType = type
            view.post { view.callback?.onCarriedItemChanged(type) }
        }
    }

    // Reports the player's static charge to the button around it, in 2% steps so the UI thread
    // only hears about visible changes.
    private fun checkStaticCharge(engine: GameEngine) {
        val player = engine.player
        val step = if (player.alive) (player.staticCharge * CHARGE_STEPS).toInt() else 0
        if (step != lastChargeStep) {
            lastChargeStep = step
            val charge = step / CHARGE_STEPS.toFloat()
            view.post { view.callback?.onStaticChargeChanged(charge) }
        }
    }

    private fun readSfxSettings() {
        sfxEnabled = SfxSettings.isEnabled(context)
        sfxVolume = SfxSettings.getVolume(context) / 100f
    }

    private fun playSound(effect: SoundEffectPlayer.Effect) {
        feedback.post {
            soundEffectPlayerCreated = true
            soundEffectPlayer.play(effect)
        }
    }

    private fun vibrate(effect: VibrationEffect) {
        if (VibrationSettings.isEnabled(context)) feedback.post { vibrator.vibrate(effect) }
    }

    private fun powerUpLabel(type: PowerUpType): String = when (type) {
        PowerUpType.SPEED -> context.getString(R.string.game_powerup_speed_ready)
        PowerUpType.GROWTH -> context.getString(R.string.game_powerup_growth)
        PowerUpType.INVISIBILITY -> context.getString(R.string.game_powerup_invisibility_ready)
        PowerUpType.SHIELD -> context.getString(R.string.game_powerup_shield)
        PowerUpType.REPEL -> context.getString(R.string.game_powerup_repel_ready)
        PowerUpType.FREEZE -> context.getString(R.string.game_powerup_freeze_ready)
        PowerUpType.HOOK -> context.getString(R.string.game_powerup_hook_ready)
        PowerUpType.SPEED_UP -> context.getString(R.string.game_powerup_speed_permanent)
        PowerUpType.AGILITY_UP -> context.getString(R.string.game_powerup_agility_permanent)
        PowerUpType.POTENCY_UP -> context.getString(R.string.game_powerup_potency_permanent)
    }

    companion object {
        // How long a balloon takes to swell to its new size after swallowing another (time
        // constant, seconds), and how many smudges of swallowed colors it can carry at once.
        private const val SWELL_SECONDS = 0.12f
        // The death sequence: how slow, for how long, and the ease back to full speed (seconds of
        // real time); how far the camera closes in and where it settles to watch; how soon a tap
        // counts and when the prompt to tap appears.
        private const val DEATH_SLOW_SCALE = 0.25f
        private const val DEATH_SLOW_SECONDS = 0.9f
        private const val DEATH_EASE_SECONDS = 1.1f
        private const val DEATH_ZOOM_IN = 0.28f
        private const val DEATH_ZOOM_WATCH = 0.12f
        private const val DEATH_CAMERA_SMOOTHING = 0.35f
        private const val DEATH_TAP_GRACE_SECONDS = 0.6f
        private const val DEATH_PROMPT_SECONDS = 1.6f
        private val DEATH_CAPTION_COLOR = Color.parseColor("#FF6E6E")
        // The loose balloon: how long it flies (game seconds), how fast, and the smallest it's
        // drawn at - a balloon dies of deflation tiny, too small to follow otherwise.
        private const val LOOSE_SECONDS = 2.4f
        private const val LOOSE_SPEED = 620f
        private const val LOOSE_MIN_RADIUS = 24f
        // A power-up's icon is drawn this many times its radius across.
        private const val POWERUP_ICON_SCALE = 2.3f
        private const val MAX_STAINS = 4

        private const val PARTICLE_CAPACITY = 2400
        // How strongly a range ring shows while nothing is in reach, relative to while something is.
        private const val RANGE_IDLE_EMPHASIS = 0.55f
        private const val CHARGE_STEPS = 50
        private val STATIC_COLOR = Color.parseColor("#8C9EFF")
        private val STATIC_GLOW_COLOR = Color.parseColor("#7C4DFF")
        private val STATIC_FLASH_COLOR = Color.parseColor("#B8C4FF")
        private val SHIELD_STRIKE_COLOR = Color.parseColor("#4FC3F7")
        private val SCORCH_SMOKE_COLOR = Color.parseColor("#4A4650")
        private const val BOLT_SECONDS = 0.42f
        private const val BOLT_WIDTH = 6f
        private const val BOLT_SEGMENT_LENGTH = 22f
        private const val BOLT_RESTRIKE_RATE = 30f
        private const val BOLT_FORKS = 3
        // How far past the screen edge an effect still gets spawned / a bolt still gets drawn.
        private const val NEAR_VIEW_MARGIN = 200f
        private const val BOLT_MARGIN = 120f
        private const val MAX_STRIKE_FLASH_RADIUS = 280f
        private const val MAX_STRIKE_SMOKE_SIZE = 130f
        private const val MAX_BOLT_POINTS = 40
        private const val SHAKE_DECAY = 9f
        private const val SCREEN_FLASH_FADE = 4f
        private const val SETTLE_AFTER_END_SECONDS = 2f
        private const val FLOOR_CELL = 200f
        // dp.
        private const val ACHIEVEMENT_ROW = 30f
        private const val ACHIEVEMENT_CHIP_HEIGHT = 26f

        private const val BACKGROUND_R = 0x0F / 255f
        private const val BACKGROUND_G = 0x16 / 255f
        private const val BACKGROUND_B = 0x20 / 255f
        private val FLOOR_COLOR_A = Color.parseColor("#121B26")
        private val FLOOR_COLOR_B = Color.parseColor("#0B1119")
        private val BORDER_COLOR = Color.parseColor("#FFC107")
        private val ACCENT_COLOR = Color.parseColor("#FFC107")
        private val SAFE_ZONE_FILL_COLOR = Color.argb(90, 200, 40, 40)
        private val SAFE_ZONE_EDGE_COLOR = Color.parseColor("#EF5350")
        private val SAFE_ZONE_GLOW_COLOR = Color.parseColor("#FF5252")
        private val NEXT_ZONE_COLOR = Color.parseColor("#FFD54F")
        private val SUPPLY_BEACON_COLOR = Color.parseColor("#4FC3F7")
        private val THREAT_COLOR = Color.parseColor("#EF5350")
        private val PREY_COLOR = Color.parseColor("#8BC34A")
        private val PLAYER_GAIN_COLOR = Color.parseColor("#8BC34A")
        private val HUD_PANEL_COLOR = Color.parseColor("#0A0F16")
        private val ACHIEVEMENT_COLOR = Color.parseColor("#FFD700")
        private val DEFLATE_SMOKE_COLOR = Color.parseColor("#9AA7B2")

        private val FLOATING_TEXT_STYLE = TextStyle(34f, bold = true, align = TextStyle.Align.CENTER)

        // Single source of truth for each power-up's color - the pickup, its halo, its use
        // ripple and the stat pips all share it.
        fun powerUpColor(type: PowerUpType): Int = POWER_UP_COLORS[type.ordinal]

        private val POWER_UP_COLORS = PowerUpType.values().map {
            when (it) {
                // Fluorescent, but each in the color family it always had, and the look-alike
                // pairs (ice/shield, speed/agility, repel/potency) pulled well apart.
                PowerUpType.SPEED -> Color.parseColor("#FFE600")
                PowerUpType.GROWTH -> Color.parseColor("#39FF14")
                PowerUpType.INVISIBILITY -> Color.parseColor("#A64DFF")
                PowerUpType.SHIELD -> Color.parseColor("#2979FF")
                PowerUpType.REPEL -> Color.parseColor("#FF3FA4")
                PowerUpType.FREEZE -> Color.parseColor("#A8F0FF")
                PowerUpType.HOOK -> Color.parseColor("#D8E0E8")
                PowerUpType.SPEED_UP -> Color.parseColor("#FF8C00")
                PowerUpType.AGILITY_UP -> Color.parseColor("#00E5A0")
                PowerUpType.POTENCY_UP -> Color.parseColor("#FF2A2A")
            }
        }.toIntArray()
    }
}
