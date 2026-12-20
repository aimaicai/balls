package com.hyperionsoftware.balls.ui.gdx

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.TextureData
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.MathUtils
import com.badlogic.gdx.utils.GdxRuntimeException
import com.hyperionsoftware.balls.cosmetics.BalloonSticker
import com.hyperionsoftware.balls.cosmetics.ExhaustStyle
import com.hyperionsoftware.balls.game.PowerUpType
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Every sprite the game draws, generated once at startup with the regular Android Canvas (so
// shapes get proper antialiasing, gradients and blur) and uploaded as a single texture -
// GameRenderer/RaceRenderer can then draw an entire frame through one SpriteBatch with almost
// no texture switches. Nothing is loaded from files; the art is the same code-drawn look the
// old Canvas renderer had, just baked.
//
// Pixels are stored premultiplied by alpha (that's how Android bitmaps hold them anyway), so
// Painter blends with GL_ONE / GL_ONE_MINUS_SRC_ALPHA: no dark fringes when soft white edges
// are tinted and filtered, and additive glows come for free with the same textures.
class Atlas {
    val texture: Texture = Texture(GeneratedTextureData(WIDTH, HEIGHT, useMipMaps = true) { drawAtlas(it) }).apply {
        // Bilinear within the nearest mip level: visually indistinguishable here from full
        // trilinear filtering, at about half the texture sampling work.
        setFilter(Texture.TextureFilter.MipMapLinearNearest, Texture.TextureFilter.Linear)
    }

    // A plain white disc whose radius is DISC_RADIUS_FRACTION of the region's full side - so a
    // circle of radius r takes a sprite DISC_SPRITE_SCALE * r on each side.
    val disc = region(slot(0), CELL)
    // Soft round falloff, white at the center to transparent at the edge (gaussian-ish) - smoke,
    // exhaust puffs, glows and drop shadows.
    val glow = region(slot(1), CELL)
    // Isosceles triangle, apex at the top center, base along the bottom - see Painter.triangle.
    val triangle = region(slot(2), CELL)
    // A solid white block (sampled well inside it, so filtering never reaches its edge) for
    // rectangles and flat-colored quads, and two "antialiased line" strips whose alpha ramps up
    // and back down across their height: drawn stretched across a line's width, the ramps give
    // it soft edges at any length. The thin one suits strokes a few pixels wide, the thick one
    // keeps a crisp edge on very wide bands.
    val white = TextureRegion(texture, slot(4).x + 8, slot(4).y + 8, 16, 16)
    // Both strips are drawn much wider than these regions, which sample only their middle: a
    // line is many quads laid end to end, and any filtering into the transparent texels beside
    // a strip would show as a faint seam at every joint between them.
    val thinLine = TextureRegion(texture, slot(4).x + 64 + 24, slot(4).y, 16, THIN_LINE_HEIGHT)
    val thickLine = TextureRegion(texture, slot(4).x + 128 + 24, slot(4).y, 16, CELL)
    val gameIcons: Array<TextureRegion> = Array(PowerUpType.values().size) { iconRegion(slot(5), it) }
    val raceIcons: Array<TextureRegion> = Array(PowerUpType.values().size) { iconRegion(slot(6), it) }
    private val exhaustStyleRegions: Array<TextureRegion?> = arrayOfNulls(ExhaustStyle.values().size)
    private val stickerRegions: Array<TextureRegion?> = arrayOfNulls(BalloonSticker.values().size)
    // A four-pointed sparkle, for glints and pop particles.
    val sparkle = region(slot(18), CELL)
    // A balloon's glossy highlights - drawn on their own, unrotated (see BalloonPainter.drawBody).
    // Centered on the balloon, only HIGHLIGHT_EXTENT radii to each side: just what they cover.
    val highlight = region(slot(19), CELL)
    // A balloon's white silhouette - the real-balloon teardrop with its neck and tied knot,
    // pointing "up" (its front, the way it travels), centered on the balloon's center and
    // spanning BALLOON_EXTENT radii to each side. See balloonPath.
    val balloon = region(slot(20), CELL)
    // A six-armed snowflake, softly glowing - frost particles and the freeze effects.
    val snowflake = region(slot(21), CELL)
    // A frozen balloon's coat of ice, cut to the same silhouette and laid out exactly like
    // `balloon`: frosted white at the rim, clear in the middle, with cracks and crystals across it.
    val frost = region(slot(22), CELL)
    // A shield's bubble: a honeycomb of light, faint in the middle and strongest toward its rim,
    // in a circle SHIELD_RADIUS_FRACTION of the cell's half side across.
    val hexShield = region(slot(23), CELL)

    // Balloon shading, pre-rotated for LIGHTING_VARIANTS facing angles and cut to the balloon
    // silhouette - see drawLightingVariant for why it can't just be one texture.
    val lighting: Array<TextureRegion> = Array(LIGHTING_VARIANTS) { index ->
        val slotIndex = 10 + index / 4
        val sub = index % 4
        val origin = slot(slotIndex)
        flipped(TextureRegion(texture, origin.x + (sub % 2) * HALF_CELL, origin.y + (sub / 2) * HALF_CELL, HALF_CELL, HALF_CELL))
    }

    init {
        ExhaustStyle.values().forEachIndexed { index, style ->
            if (style != ExhaustStyle.CLASSIC) {
                val sub = EXHAUST_STYLE_ORDER.indexOf(style)
                val origin = slot(7)
                exhaustStyleRegions[index] = flipped(
                    TextureRegion(texture, origin.x + (sub % 2) * HALF_CELL, origin.y + (sub / 2) * HALF_CELL, HALF_CELL, HALF_CELL)
                )
            }
        }
        BalloonSticker.values().forEachIndexed { index, sticker ->
            if (sticker != BalloonSticker.NONE) {
                val position = index - 1
                val origin = slot(8 + position / 4)
                val sub = position % 4
                stickerRegions[index] = flipped(
                    TextureRegion(texture, origin.x + (sub % 2) * HALF_CELL, origin.y + (sub / 2) * HALF_CELL, HALF_CELL, HALF_CELL)
                )
            }
        }
        flipped(white)
        flipped(thinLine)
        flipped(thickLine)
    }

    // CLASSIC uses the plain glow (see Painter.exhaustPuff), every other style its own shape.
    fun exhaustPuff(style: ExhaustStyle): TextureRegion = exhaustStyleRegions[style.ordinal] ?: glow

    fun sticker(sticker: BalloonSticker): TextureRegion? = stickerRegions[sticker.ordinal]

    fun dispose() {
        texture.dispose()
    }

    private class Slot(val x: Int, val y: Int)

    private fun slot(index: Int) = Slot((index % COLUMNS) * CELL, (index / COLUMNS) * CELL)

    private fun region(slot: Slot, size: Int) = flipped(TextureRegion(texture, slot.x, slot.y, size, size))

    private fun iconRegion(slot: Slot, index: Int) =
        flipped(TextureRegion(texture, slot.x + (index % 4) * ICON_CELL, slot.y + (index / 4) * ICON_CELL, ICON_CELL, ICON_CELL))

    // The renderers use a y-down camera (so world coordinates match the old Canvas ones exactly),
    // which would otherwise draw every region upside down.
    private fun flipped(region: TextureRegion): TextureRegion = region.apply { flip(false, true) }

    companion object {
        const val WIDTH = 2048
        const val HEIGHT = 1024
        const val CELL = 256
        const val HALF_CELL = CELL / 2
        const val ICON_CELL = 64
        const val COLUMNS = WIDTH / CELL
        const val THIN_LINE_HEIGHT = 32
        const val LIGHTING_VARIANTS = 32

        // A disc's radius is this fraction of its region's full side, leaving transparent
        // padding so mipmapped neighbours never bleed into each other.
        const val DISC_RADIUS_FRACTION = 0.4375f
        const val DISC_SPRITE_SCALE = 1f / DISC_RADIUS_FRACTION

        // Game-icon artwork is drawn this many times bigger than its world size (see
        // drawGameIcon) and race letters at RACE_ICON_SCALE - Painter scales them back down.
        const val GAME_ICON_SCALE = 3.0f
        const val RACE_ICON_SCALE = 2.5f
        // Exhaust-style puffs and stickers are drawn with a shape "size" of this many pixels
        // inside their 128px cell.
        const val PUFF_BAKE_RADIUS = 36f
        const val STICKER_BAKE_SIZE = 48f

        private val EXHAUST_STYLE_ORDER = listOf(
            ExhaustStyle.BUBBLES, ExhaustStyle.STARDUST, ExhaustStyle.HEARTS, ExhaustStyle.CLOUDS
        )

        private fun drawAtlas(bitmap: Bitmap) {
            val canvas = Canvas(bitmap)
            fun at(index: Int, size: Int = CELL, sub: Int = 0, subSize: Int = size, draw: (Canvas) -> Unit) {
                val x = (index % COLUMNS) * CELL + (sub % (CELL / subSize)) * subSize
                val y = (index / COLUMNS) * CELL + (sub / (CELL / subSize)) * subSize
                canvas.save()
                canvas.translate(x.toFloat(), y.toFloat())
                canvas.clipRect(0, 0, subSize, subSize)
                draw(canvas)
                canvas.restore()
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val center = CELL / 2f
            val discRadius = center * DISC_RADIUS_FRACTION * 2f

            at(0) { it.drawCircle(center, center, discRadius, paint.reset(Color.WHITE)) }

            at(1) {
                val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = RadialGradient(
                        center, center, center * GLOW_RADIUS_FRACTION,
                        intArrayOf(Color.WHITE, Color.argb(150, 255, 255, 255), Color.argb(40, 255, 255, 255), Color.TRANSPARENT),
                        floatArrayOf(0f, 0.35f, 0.7f, 1f),
                        Shader.TileMode.CLAMP
                    )
                }
                it.drawCircle(center, center, center * GLOW_RADIUS_FRACTION, glowPaint)
            }

            at(2) {
                val path = Path().apply {
                    moveTo(center, TRIANGLE_APEX_Y)
                    lineTo(center + TRIANGLE_HALF_BASE, TRIANGLE_BASE_Y)
                    lineTo(center - TRIANGLE_HALF_BASE, TRIANGLE_BASE_Y)
                    close()
                }
                it.drawPath(path, paint.reset(Color.WHITE))
            }

            at(4) {
                it.drawRect(0f, 0f, 32f, 32f, paint.reset(Color.WHITE))
                drawLineStrip(it, 64f, THIN_LINE_HEIGHT.toFloat(), 7f)
                drawLineStrip(it, 128f, CELL.toFloat(), 3f)
            }

            PowerUpType.values().forEachIndexed { index, type ->
                at(5, sub = index, subSize = ICON_CELL) { drawGameIcon(it, type) }
                at(6, sub = index, subSize = ICON_CELL) { drawRaceIcon(it, type) }
            }

            EXHAUST_STYLE_ORDER.forEachIndexed { index, style ->
                at(7, sub = index, subSize = HALF_CELL) {
                    val puffPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.WHITE
                        maskFilter = BlurMaskFilter(PUFF_BAKE_RADIUS * 0.28f, BlurMaskFilter.Blur.NORMAL)
                    }
                    style.drawPuff(it, puffPaint, HALF_CELL / 2f, HALF_CELL / 2f, PUFF_BAKE_RADIUS)
                }
            }

            BalloonSticker.values().filter { it != BalloonSticker.NONE }.forEachIndexed { position, sticker ->
                at(8 + position / 4, sub = position % 4, subSize = HALF_CELL) {
                    // Same ink colors GameView used, at full opacity - Painter applies the
                    // sticker's own 235/255 alpha (and the balloon's invisibility fade) on top.
                    val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F5F5F5") }
                    val detail = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 0x21, 0x21, 0x21) }
                    it.translate(HALF_CELL / 2f, HALF_CELL / 2f)
                    sticker.drawInto(it, ink, detail, STICKER_BAKE_SIZE)
                }
            }

            for (index in 0 until LIGHTING_VARIANTS) {
                at(10 + index / 4, sub = index % 4, subSize = HALF_CELL) {
                    drawLightingVariant(it, index * 360f / LIGHTING_VARIANTS)
                }
            }

            at(18) { drawSparkle(it, center) }
            at(19) { drawHighlight(it) }
            at(20) {
                it.translate(center, center)
                it.drawPath(balloonPath(center / BALLOON_EXTENT), paint.reset(Color.WHITE))
            }
            at(21) { drawSnowflake(it, center) }
            at(22) { drawFrost(it) }
            at(23) { drawHexShield(it, center) }
        }

        private fun drawSnowflake(canvas: Canvas, center: Float) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = center * 0.09f
                maskFilter = BlurMaskFilter(3f, BlurMaskFilter.Blur.NORMAL)
            }
            val arm = center * 0.78f
            canvas.save()
            canvas.translate(center, center)
            for (i in 0 until 6) {
                canvas.drawLine(0f, 0f, 0f, -arm, paint)
                // Two pairs of little branches along each arm, the outer pair shorter.
                for ((at, length) in listOf(0.45f to 0.3f, 0.72f to 0.2f)) {
                    val y = -arm * at
                    val reach = arm * length
                    canvas.drawLine(0f, y, reach * 0.8f, y - reach * 0.6f, paint)
                    canvas.drawLine(0f, y, -reach * 0.8f, y - reach * 0.6f, paint)
                }
                canvas.rotate(60f)
            }
            canvas.restore()
            paint.style = Paint.Style.FILL
            canvas.drawCircle(center, center, center * 0.12f, paint)
        }

        // Baked in the balloon sprite's own layout (see `balloon`), so it rotates and deforms
        // with the body like any other balloon layer.
        private fun drawFrost(canvas: Canvas) {
            val size = CELL
            val layer = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val layerCanvas = Canvas(layer)
            val center = size / 2f
            val unit = center / BALLOON_EXTENT
            layerCanvas.translate(center, center)
            layerCanvas.scale(unit, unit)
            // Rime thickest where the latex curves away, thinning to clear ice in the middle.
            val rime = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    0f, -0.05f, 1.25f,
                    intArrayOf(Color.argb(40, 255, 255, 255), Color.argb(70, 255, 255, 255), Color.argb(235, 255, 255, 255)),
                    floatArrayOf(0f, 0.55f, 0.95f),
                    Shader.TileMode.CLAMP
                )
            }
            layerCanvas.drawRect(-2f, -2f, 2f, 2f, rime)
            val random = java.util.Random(7)
            // Frost blooms: soft white patches clustered toward the rim.
            val bloom = Paint(Paint.ANTI_ALIAS_FLAG)
            repeat(14) {
                val angle = random.nextFloat() * MathUtils.PI2
                val distance = 0.55f + random.nextFloat() * 0.4f
                val x = cos(angle) * distance
                val y = sin(angle) * distance
                val radius = 0.12f + random.nextFloat() * 0.16f
                bloom.shader = RadialGradient(
                    x, y, radius,
                    intArrayOf(Color.argb(150, 255, 255, 255), Color.TRANSPARENT), null, Shader.TileMode.CLAMP
                )
                layerCanvas.drawCircle(x, y, radius, bloom)
            }
            // Cracks: jagged lines creeping in from the rim, each forking once.
            val crack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(210, 255, 255, 255)
                style = Paint.Style.STROKE
                strokeWidth = 0.022f
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
            repeat(9) {
                val angle = random.nextFloat() * MathUtils.PI2
                var x = cos(angle) * 1.05f
                var y = sin(angle) * 1.05f
                var heading = angle + MathUtils.PI
                val path = Path().apply { moveTo(x, y) }
                val steps = 4 + random.nextInt(3)
                var forkX = x
                var forkY = y
                for (step in 0 until steps) {
                    heading += (random.nextFloat() - 0.5f) * 1.1f
                    val length = 0.07f + random.nextFloat() * 0.07f
                    x += cos(heading) * length
                    y += sin(heading) * length
                    path.lineTo(x, y)
                    if (step == 1) {
                        forkX = x
                        forkY = y
                    }
                }
                val forkHeading = heading + if (random.nextBoolean()) 0.9f else -0.9f
                path.moveTo(forkX, forkY)
                path.lineTo(forkX + cos(forkHeading) * 0.14f, forkY + sin(forkHeading) * 0.14f)
                layerCanvas.drawPath(path, crack)
            }
            // A few tiny crystals catching the light.
            val crystal = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            repeat(10) {
                val angle = random.nextFloat() * MathUtils.PI2
                val distance = 0.3f + random.nextFloat() * 0.6f
                layerCanvas.drawCircle(cos(angle) * distance, sin(angle) * distance, 0.018f + random.nextFloat() * 0.015f, crystal)
            }
            layerCanvas.setMatrix(null)
            val outside = balloonPath(unit).apply {
                offset(center, center)
                fillType = Path.FillType.INVERSE_WINDING
            }
            val clear = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
            layerCanvas.drawPath(outside, clear)
            canvas.drawBitmap(layer, 0f, 0f, null)
            layer.recycle()
        }

        private fun drawHexShield(canvas: Canvas, center: Float) {
            val size = CELL
            val layer = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val layerCanvas = Canvas(layer)
            val radius = center * SHIELD_RADIUS_FRACTION
            val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
            }
            // Flat-topped hexagons, `side` long, tiling the cell.
            val side = radius / 4.2f
            val columnStep = side * 1.5f
            val rowStep = side * sqrt(3f)
            val hex = Path()
            var column = 0
            var x = center - columnStep * 6
            while (x <= center + columnStep * 6) {
                var y = center - rowStep * 6 + if (column % 2 == 1) rowStep / 2f else 0f
                while (y <= center + rowStep * 6) {
                    hex.reset()
                    for (k in 0..5) {
                        val a = k * MathUtils.PI2 / 6f
                        val px = x + cos(a) * side
                        val py = y + sin(a) * side
                        if (k == 0) hex.moveTo(px, py) else hex.lineTo(px, py)
                    }
                    hex.close()
                    layerCanvas.drawPath(hex, line)
                    y += rowStep
                }
                x += columnStep
                column++
            }
            // Fade the honeycomb from almost nothing in the middle to full at the rim, then cut
            // it to the bubble's circle.
            val mask = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    center, center, radius,
                    intArrayOf(Color.argb(25, 0, 0, 0), Color.argb(70, 0, 0, 0), Color.argb(255, 0, 0, 0), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.55f, 0.94f, 1f),
                    Shader.TileMode.CLAMP
                )
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            }
            layerCanvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), mask)
            canvas.drawBitmap(layer, 0f, 0f, null)
            layer.recycle()
        }

        // A real party balloon's outline (see BalloonOutline), front (direction of travel) up.
        fun balloonPath(unit: Float): Path = Path().apply {
            fun curves(segments: FloatArray) {
                for (s in segments.indices step 6) {
                    cubicTo(
                        segments[s] * unit, segments[s + 1] * unit,
                        segments[s + 2] * unit, segments[s + 3] * unit,
                        segments[s + 4] * unit, segments[s + 5] * unit
                    )
                }
            }
            moveTo(0f, BalloonOutline.TOP_Y * unit)
            curves(BalloonOutline.RIGHT_HALF)
            lineTo(-BalloonOutline.NECK_HALF_WIDTH * unit, NECK_Y * unit)
            curves(BalloonOutline.LEFT_HALF)
            close()
            // The knot: a small pinched bulb right under the neck, and its rolled lip.
            addOval(-0.085f * unit, (NECK_Y - 0.03f) * unit, 0.085f * unit, (KNOT_END_Y - 0.035f) * unit, Path.Direction.CW)
            addRoundRect(
                -0.11f * unit, (KNOT_END_Y - 0.05f) * unit, 0.11f * unit, KNOT_END_Y * unit,
                0.03f * unit, 0.03f * unit, Path.Direction.CW
            )
        }

        // Balloons rotate to face their direction of travel, but their light comes from a fixed
        // direction (upper left) no matter which way they face - the old renderer clipped
        // world-aligned shading to the rotated silhouette every frame, which a sprite can't do.
        // Instead this bakes the world-aligned shading as seen from inside a balloon rotated by
        // `angleDeg`, cut to the balloon's silhouette, so the shading sprite can simply share
        // the body's own transform and still match its outline exactly. It's a soft,
        // low-contrast gradient, so snapping to the nearest of variants 11.25 degrees apart
        // never visibly steps; the sharp highlights, which would, are drawn separately (see
        // drawHighlight).
        private fun drawLightingVariant(canvas: Canvas, angleDeg: Float) {
            val size = HALF_CELL
            val layer = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val layerCanvas = Canvas(layer)
            val center = size / 2f
            val unit = center / BALLOON_EXTENT

            layerCanvas.save()
            layerCanvas.translate(center, center)
            layerCanvas.scale(unit, unit)
            layerCanvas.rotate(-angleDeg)
            // From here on, units are balloon radii in world orientation (y down): darker away
            // from the light at the upper left.
            val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    -0.35f, -0.42f, 1.75f,
                    intArrayOf(Color.TRANSPARENT, Color.argb(24, 0, 0, 0), Color.argb(125, 0, 0, 0)),
                    floatArrayOf(0f, 0.4f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            layerCanvas.drawRect(-2f, -2f, 2f, 2f, shade)
            layerCanvas.restore()

            // Latex is a little translucent: light passes through the middle, while the edge,
            // seen at a grazing angle through more rubber, reads deeper. This one follows the
            // balloon itself, so it's drawn in the sprite's own (unrotated) space.
            layerCanvas.save()
            layerCanvas.translate(center, center)
            layerCanvas.scale(unit, unit)
            val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    0f, -0.08f, 1.2f,
                    intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(70, 0, 0, 0)),
                    floatArrayOf(0f, 0.68f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            layerCanvas.drawRect(-2f, -2f, 2f, 2f, rim)
            layerCanvas.restore()

            // Cut it to the silhouette with an antialiased edge, rather than a hard clip: clear
            // everything outside it. An xfermode only touches the pixels its shape covers, hence
            // the inverse-filled path.
            val outside = balloonPath(unit).apply {
                offset(center, center)
                fillType = Path.FillType.INVERSE_WINDING
            }
            val clear = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
            layerCanvas.drawPath(outside, clear)

            canvas.drawBitmap(layer, 0f, 0f, null)
            layer.recycle()
        }

        // The glossy highlights of a lit balloon: a long soft streak on the upper left following
        // the curve of the latex, a small bright glint at its top, and a fainter streak on the
        // right where the light wraps around. Unlike the shading they don't depend on which way
        // the balloon faces, so they're drawn unrotated and glide smoothly as it turns - all of
        // them stay within 0.8 radii of the center, which is inside the outline at any angle.
        private fun drawHighlight(canvas: Canvas) {
            val center = CELL / 2f
            val unit = center / HIGHLIGHT_EXTENT
            canvas.translate(center, center)
            canvas.scale(unit, unit)
            // Latex has a satin sheen rather than glass's sharp reflections: a broad, soft glow
            // under a gentler streak, and only a muted glint - crisp bright highlights were what
            // made the balloons read as glass baubles.
            drawStreak(canvas, -0.3f, -0.3f, 0.3f, 0.36f, 22f, 55)
            drawStreak(canvas, -0.4f, -0.34f, 0.16f, 0.29f, 22f, 115)
            drawStreak(canvas, 0.6f, -0.06f, 0.07f, 0.2f, -12f, 45)
            val glint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    -0.33f, -0.55f, 0.11f,
                    intArrayOf(Color.argb(140, 255, 255, 255), Color.TRANSPARENT),
                    null,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(-0.33f, -0.55f, 0.11f, glint)
        }

        // A soft-edged elliptical streak of light, centered at (x, y), tilted by `angle`.
        private fun drawStreak(canvas: Canvas, x: Float, y: Float, halfWidth: Float, halfLength: Float, angle: Float, alpha: Int) {
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(angle)
            canvas.scale(halfWidth, halfLength)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    0f, 0f, 1f,
                    intArrayOf(Color.argb(alpha, 255, 255, 255), Color.argb(alpha / 2, 255, 255, 255), Color.TRANSPARENT),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(0f, 0f, 1f, paint)
            canvas.restore()
        }

        // Fully opaque in the middle, ramping to transparent over `ramp` pixels at the top and
        // bottom edges - see Atlas.thinLine.
        private fun drawLineStrip(canvas: Canvas, x: Float, height: Float, ramp: Float) {
            val paint = Paint().apply {
                shader = LinearGradient(
                    0f, 0f, 0f, height,
                    intArrayOf(Color.TRANSPARENT, Color.WHITE, Color.WHITE, Color.TRANSPARENT),
                    floatArrayOf(0f, ramp / height, 1f - ramp / height, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(x, 0f, x + 64f, height, paint)
        }

        private fun drawSparkle(canvas: Canvas, center: Float) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                maskFilter = BlurMaskFilter(6f, BlurMaskFilter.Blur.NORMAL)
            }
            val arm = center * 0.8f
            val waist = center * 0.12f
            val path = Path().apply {
                moveTo(center, center - arm)
                lineTo(center + waist, center - waist)
                lineTo(center + arm, center)
                lineTo(center + waist, center + waist)
                lineTo(center, center + arm)
                lineTo(center - waist, center + waist)
                lineTo(center - arm, center)
                lineTo(center - waist, center - waist)
                close()
            }
            canvas.drawPath(path, paint)
            canvas.drawCircle(center, center, center * 0.16f, paint)
        }

        // The exact icon artwork GameView drew around each power-up's center, scaled up by
        // GAME_ICON_SCALE so it stays sharp.
        private fun drawGameIcon(canvas: Canvas, type: PowerUpType) {
            val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                // Bold: the power-ups are drawn as nothing but their icon now, about 50px across.
                strokeWidth = 3.2f
            }
            canvas.translate(ICON_CELL / 2f, ICON_CELL / 2f)
            canvas.scale(GAME_ICON_SCALE, GAME_ICON_SCALE)
            val cx = 0f
            val cy = 0f
            when (type) {
                PowerUpType.SPEED -> for (i in 0..1) {
                    val ox = cx - 5f + i * 7f
                    canvas.drawLine(ox - 4f, cy - 6f, ox + 4f, cy, iconPaint)
                    canvas.drawLine(ox + 4f, cy, ox - 4f, cy + 6f, iconPaint)
                }
                PowerUpType.GROWTH -> {
                    canvas.drawLine(cx - 7f, cy, cx + 7f, cy, iconPaint)
                    canvas.drawLine(cx, cy - 7f, cx, cy + 7f, iconPaint)
                }
                PowerUpType.INVISIBILITY -> {
                    iconPaint.style = Paint.Style.STROKE
                    canvas.drawCircle(cx, cy, 7f, iconPaint)
                    iconPaint.style = Paint.Style.FILL
                    canvas.drawLine(cx - 8f, cy - 8f, cx + 8f, cy + 8f, iconPaint)
                }
                PowerUpType.SHIELD -> {
                    iconPaint.style = Paint.Style.STROKE
                    val path = Path().apply {
                        moveTo(cx, cy - 8f)
                        lineTo(cx + 7f, cy - 4f)
                        lineTo(cx + 7f, cy + 4f)
                        lineTo(cx, cy + 9f)
                        lineTo(cx - 7f, cy + 4f)
                        lineTo(cx - 7f, cy - 4f)
                        close()
                    }
                    canvas.drawPath(path, iconPaint)
                }
                PowerUpType.REPEL -> {
                    val dirs = arrayOf(0.707f to 0.707f, -0.707f to 0.707f, 0.707f to -0.707f, -0.707f to -0.707f)
                    for ((dx, dy) in dirs) {
                        canvas.drawLine(cx + dx * 3f, cy + dy * 3f, cx + dx * 9f, cy + dy * 9f, iconPaint)
                    }
                }
                PowerUpType.FREEZE -> {
                    canvas.drawLine(cx - 8f, cy, cx + 8f, cy, iconPaint)
                    canvas.drawLine(cx - 6f, cy - 6f, cx + 6f, cy + 6f, iconPaint)
                    canvas.drawLine(cx - 6f, cy + 6f, cx + 6f, cy - 6f, iconPaint)
                }
                PowerUpType.HOOK -> {
                    iconPaint.style = Paint.Style.STROKE
                    val path = Path().apply {
                        moveTo(cx - 3f, cy - 8f)
                        lineTo(cx - 3f, cy + 2f)
                        quadTo(cx - 3f, cy + 8f, cx + 4f, cy + 6f)
                    }
                    canvas.drawPath(path, iconPaint)
                }
                PowerUpType.SPEED_UP -> for (i in 0..1) {
                    val oy = cy + 5f - i * 7f
                    canvas.drawLine(cx - 6f, oy + 4f, cx, oy - 4f, iconPaint)
                    canvas.drawLine(cx, oy - 4f, cx + 6f, oy + 4f, iconPaint)
                }
                PowerUpType.AGILITY_UP -> {
                    iconPaint.style = Paint.Style.STROKE
                    canvas.drawArc(cx - 7f, cy - 7f, cx + 7f, cy + 7f, -30f, 270f, false, iconPaint)
                    iconPaint.style = Paint.Style.FILL
                    canvas.drawLine(cx + 6f, cy - 4f, cx + 9f, cy - 1f, iconPaint)
                    canvas.drawLine(cx + 6f, cy - 4f, cx + 3f, cy - 6f, iconPaint)
                }
                PowerUpType.POTENCY_UP -> {
                    val boltPath = Path().apply {
                        moveTo(cx + 2f, cy - 9f)
                        lineTo(cx - 4f, cy + 1f)
                        lineTo(cx, cy + 1f)
                        lineTo(cx - 2f, cy + 9f)
                        lineTo(cx + 5f, cy - 1f)
                        lineTo(cx + 1f, cy - 1f)
                        close()
                    }
                    canvas.drawPath(boltPath, iconPaint)
                }
            }
        }

        // RaceView's letter labels, baked at a fixed size - Painter scales them with the
        // power-up's own radius, same as the old textSize = radius.
        private fun drawRaceIcon(canvas: Canvas, type: PowerUpType) {
            val label = when (type) {
                PowerUpType.SPEED -> ">>"
                PowerUpType.GROWTH -> "+"
                PowerUpType.INVISIBILITY -> "?"
                PowerUpType.SHIELD -> "S"
                PowerUpType.REPEL -> "R"
                PowerUpType.FREEZE -> "F"
                PowerUpType.HOOK -> "H"
                PowerUpType.SPEED_UP -> "SU"
                PowerUpType.AGILITY_UP -> "AU"
                PowerUpType.POTENCY_UP -> "PU"
            }
            val textSize = 16f * RACE_ICON_SCALE
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                this.textSize = textSize
                isFakeBoldText = true
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(label, ICON_CELL / 2f, ICON_CELL / 2f + textSize * 0.35f, paint)
        }

        private fun Paint.reset(color: Int): Paint = apply {
            this.color = color
            style = Paint.Style.FILL
            shader = null
            maskFilter = null
        }

        // Balloon sprites (silhouette, shading, highlights) span this many balloon radii on
        // each side of the balloon's center - enough for the neck and knot.
        const val BALLOON_EXTENT = 1.42f
        // The shield bubble's radius inside its cell, as a fraction of half the cell.
        const val SHIELD_RADIUS_FRACTION = 0.94f
        // How far the glow reaches into its cell, as a fraction of half the cell.
        const val GLOW_RADIUS_FRACTION = (HALF_CELL - 4f) / HALF_CELL
        const val BALLOON_SPRITE_SCALE = BALLOON_EXTENT * 2f
        const val HIGHLIGHT_EXTENT = 0.85f
        // Along the balloon's back, in radii from its center: where the neck closes, and the far
        // end of the knot, where the string is tied on.
        const val NECK_Y = 1.1f
        const val KNOT_END_Y = 1.32f

        // Triangle geometry inside its 256px cell - Painter.triangle maps it onto any base/tip.
        const val TRIANGLE_APEX_Y = 24f
        const val TRIANGLE_BASE_Y = 232f
        const val TRIANGLE_HALF_BASE = 104f
    }
}

// A texture whose pixels are drawn by `draw` into an Android bitmap. Managed: if the GL
// context is ever lost, libGDX simply calls prepare() again and the art is redrawn - nothing
// has to be kept around in memory just in case.
class GeneratedTextureData(
    private val width: Int,
    private val height: Int,
    private val useMipMaps: Boolean,
    private val draw: (Bitmap) -> Unit
) : TextureData {
    private var pixmap: Pixmap? = null

    override fun getType() = TextureData.TextureDataType.Pixmap
    override fun isPrepared() = pixmap != null

    override fun prepare() {
        if (pixmap != null) throw GdxRuntimeException("Already prepared")
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(bitmap)
        pixmap = bitmap.toPremultipliedPixmap()
        bitmap.recycle()
    }

    override fun consumePixmap(): Pixmap {
        val result = pixmap ?: throw GdxRuntimeException("Call prepare() first")
        pixmap = null
        return result
    }

    override fun disposePixmap() = true
    override fun consumeCustomData(target: Int) = throw GdxRuntimeException("Not a custom texture")
    override fun getWidth() = width
    override fun getHeight() = height
    override fun getFormat() = Pixmap.Format.RGBA8888
    override fun useMipMaps() = useMipMaps
    override fun isManaged() = true
}

// ARGB_8888 bitmaps already sit in memory as premultiplied R,G,B,A bytes - exactly an RGBA8888
// pixmap's layout - so this is a straight copy.
fun Bitmap.toPremultipliedPixmap(): Pixmap {
    val pixmap = Pixmap(width, height, Pixmap.Format.RGBA8888)
    pixmap.blending = Pixmap.Blending.None
    val buffer = pixmap.pixels
    buffer.position(0)
    copyPixelsToBuffer(buffer)
    buffer.position(0)
    return pixmap
}
