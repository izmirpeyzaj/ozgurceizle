package com.ozgurceizle.app

import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * Native player for Android phones and TVs (Media3 / ExoPlayer). The web
 * layer hands over every source of the chosen title (already routed through
 * the app's local proxy); when one fails, the next one takes over at the same
 * position, so a broken source never ends playback with an error screen.
 *
 * The controls are our own (PlayerView only draws the video, subtitles and the
 * buffering spinner): a bottom bar with the title, seek bar and buttons, big
 * play / ±10 s buttons in the middle, and panels for sources, audio and
 * subtitles, speed, lists and picture / sound settings. Everything works with
 * a TV remote: any key brings the controls up, Back closes the topmost thing.
 *
 * Near the end of an episode a card counts down to the next one; after a few
 * automatic advances in a row the next player asks "Hâlâ izliyor musun?".
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {
  private data class Subtitle(val url: String, val label: String, val language: String, val isDefault: Boolean)
  private data class Source(val label: String, val url: String, val isHls: Boolean, val subtitles: List<Subtitle>)
  private class ListRef(val id: String, val name: String, var contains: Boolean)
  private class TrackChoice(val key: String, val label: String, val selected: Boolean, val group: Tracks.Group?, val trackIndex: Int)

  private val ui = Handler(Looper.getMainLooper())
  private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
  private val isTv: Boolean by lazy {
    val mode = getSystemService(UI_MODE_SERVICE) as? UiModeManager
    mode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
      packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
  }
  /** Picture-in-picture: phones and tablets only (Android 8+). */
  private val pipSupported: Boolean by lazy {
    !isTv && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
      packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
  }

  /* ------------------------------------------------------------ payload */

  private var player: ExoPlayer? = null
  private var sources: List<Source> = emptyList()
  private var index = 0
  private var retriedSame = false
  /** The page can refresh the stream (false after too many refreshes). */
  private var canRefresh = false
  /** Source the user was on when playback started, reused after a refresh. */
  private var startIndexForRefresh = 0
  private var videoTitle = ""
  /** Show / movie name (bottom bar, info screen). */
  private var heading = ""
  /** "1. Sezon 3. Bölüm · Ad" for an episode, the year for a movie. */
  private var subtitleLine = ""
  private var description = ""
  private var contentType = "movie"
  /** Highest video height to pick (720 = up to 720p); 0 = no limit. Set from the app's quality setting. */
  private var maxHeight = 0
  /** Title of the next episode, when there is one. */
  private var nextTitle: String? = null
  /** Intro of this series in ms (start, end). */
  private var intro: Pair<Long, Long>? = null
  private var lists: List<ListRef> = emptyList()
  private var speed = 1f
  /** Episodes opened automatically in a row with no key press or touch (from the payload). */
  private var autoAdvances = 0

  /* ----------------------------------------------------------- settings */

  private var boost = 100
  private var night = false
  private var brightness = 100
  private var darkScene = false
  private var loudness: LoudnessEnhancer? = null
  /** DynamicsProcessing on API 28+; typed as the base class so older devices never touch it. */
  private var nightFx: AudioEffect? = null

  /* -------------------------------------------------------------- views */

  private lateinit var playerView: PlayerView
  private lateinit var dimOverlay: View
  private lateinit var washOverlay: View
  private lateinit var infoLayer: FrameLayout
  private lateinit var controls: FrameLayout
  private lateinit var bottomBar: LinearLayout
  private lateinit var seekRow: LinearLayout
  private lateinit var seekBar: SeekBar
  private lateinit var posText: TextView
  private lateinit var durText: TextView
  private lateinit var playBtn: ImageView
  private lateinit var rewindBtn: ImageView
  private lateinit var forwardBtn: ImageView
  private lateinit var avBtn: TextView
  private lateinit var speedBtn: TextView
  private lateinit var listBtn: TextView
  private lateinit var settingsBtn: TextView
  private var pipBtn: TextView? = null
  private var nextBtn: TextView? = null
  private lateinit var skipBtn: TextView
  private lateinit var nextCard: LinearLayout
  private lateinit var nextCardCount: TextView
  private lateinit var nextPlayBtn: TextView
  private lateinit var panelRoot: FrameLayout
  private lateinit var panelCard: LinearLayout

  /* -------------------------------------------------------------- state */

  private var inPip = false
  private var inIntro = false
  private var dragging = false
  private var pendingSeekMs: Long? = null
  private var playIconKind = -1
  private var panelKind: String? = null
  private var panelTitle = ""
  private var panelWide = false
  private var panelBuilder: (() -> View)? = null
  private var panelOpener: View? = null
  private var cardState = CARD_IDLE
  private var cardCountdown = 0

  private val reporter = object : Runnable {
    override fun run() {
      reportProgress()
      ui.postDelayed(this, REPORT_INTERVAL_MS)
    }
  }
  private val ticker = object : Runnable {
    override fun run() {
      tick()
      ui.postDelayed(this, TICK_MS)
    }
  }
  private val hideRunnable = Runnable {
    if (player?.isPlaying == true && panelKind == null && !dragging) hideControls()
  }
  private val infoRunnable = Runnable { maybeShowInfo() }
  private val seekCommit = Runnable {
    pendingSeekMs?.let { player?.seekTo(it) }
    pendingSeekMs = null
  }
  private val cardTick = object : Runnable {
    override fun run() {
      if (cardCountdown <= 0) {
        goNext(auto = true)
        return
      }
      nextCardCount.text = "$cardCountdown saniye içinde başlıyor"
      nextBtn?.text = "Sonraki bölüm ($cardCountdown)"
      cardCountdown--
      ui.postDelayed(this, 1_000)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    window.decorView.setBackgroundColor(Color.BLACK)
    hideSystemBars()

    val payload = intent.getStringExtra(EXTRA_PAYLOAD)?.let { runCatching { JSONObject(it) }.getOrNull() }
    if (payload == null) {
      finish()
      return
    }
    videoTitle = payload.str("title")
    heading = payload.str("heading").ifBlank { videoTitle }
    subtitleLine = payload.str("subtitle")
    description = payload.str("description")
    contentType = payload.str("contentType").ifBlank { "movie" }
    maxHeight = payload.optInt("maxHeight", 0).coerceAtLeast(0)
    sources = parseSources(payload.optJSONArray("sources"))
    index = payload.optInt("startIndex", 0).coerceIn(0, (sources.size - 1).coerceAtLeast(0))
    startIndexForRefresh = index
    canRefresh = payload.optBoolean("canRefresh", false)
    nextTitle = payload.str("next").takeIf { it.isNotBlank() }
    speed = payload.optDouble("speed", 1.0).toFloat().takeIf { it in RATES } ?: 1f
    autoAdvances = payload.optInt("autoAdvances", 0).coerceAtLeast(0)
    payload.optJSONObject("intro")?.let { o ->
      val start = o.optDouble("start", -1.0)
      val end = o.optDouble("end", -1.0)
      if (start >= 0 && end - start >= 5) intro = Pair((start * 1000).toLong(), (end * 1000).toLong())
    }
    lists = parseLists(payload.optJSONArray("lists"))
    if (sources.isEmpty()) {
      finish()
      return
    }
    boost = prefs.getInt(PREF_BOOST, 100).takeIf { it in BOOSTS } ?: 100
    night = prefs.getBoolean(PREF_NIGHT, false) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
    brightness = prefs.getInt(PREF_BRIGHTNESS, 100).takeIf { it in BRIGHTNESS_LEVELS } ?: 100
    darkScene = prefs.getBoolean(PREF_DARK_SCENE, false)

    buildUi()
    onBackPressedDispatcher.addCallback(
      this,
      object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
          handleBack()
        }
      },
    )
    createPlayer()
    applyPicture()
    play(index, startMs = (payload.optDouble("startAt", 0.0) * 1000).toLong())
    if (autoAdvances >= MAX_AUTO_ADVANCES) {
      // Several episodes went by on their own: wait for a sign of life first.
      player?.pause()
      showStillWatching()
    } else {
      showControls(focus = isTv)
    }
  }

  private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key)

  /* ====================================================== view building */

  private fun dp(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

  private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
    GradientDrawable().apply {
      cornerRadius = dp(radiusDp).toFloat()
      setColor(color)
      if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
    }

  private fun oval(color: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.OVAL
      setColor(color)
      if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
    }

  private fun states(focused: Drawable, pressed: Drawable, normal: Drawable): StateListDrawable =
    StateListDrawable().apply {
      addState(intArrayOf(android.R.attr.state_focused), focused)
      addState(intArrayOf(android.R.attr.state_pressed), pressed)
      addState(intArrayOf(), normal)
    }

  /** Focused controls grow a little (and turn accent blue through their background), so the remote's spot is always clear. */
  private fun focusGrow(view: View, scale: Float) {
    view.setOnFocusChangeListener { v, focused ->
      val s = if (focused) scale else 1f
      v.animate().scaleX(s).scaleY(s).setDuration(120).start()
    }
  }

  private fun label(value: String, sp: Float, color: Int = Color.WHITE, bold: Boolean = false): TextView =
    TextView(this).apply {
      text = value
      setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
      setTextColor(color)
      if (bold) typeface = Typeface.DEFAULT_BOLD
      setShadowLayer(4f, 0f, 1f, Color.argb(160, 0, 0, 0))
    }

  /** Rounded text button (bottom bar, cards, panels). */
  private fun pill(text: String, onClick: () -> Unit): TextView =
    TextView(this).apply {
      this.text = text
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
      gravity = Gravity.CENTER
      maxLines = 1
      setPadding(dp(16), dp(9), dp(16), dp(9))
      isFocusable = true
      isClickable = true
      background = states(
        rounded(ACCENT, 22, Color.WHITE, 2),
        rounded(ACCENT_DIM, 22),
        rounded(Color.argb(150, 0, 0, 0), 22, Color.argb(80, 255, 255, 255), 1),
      )
      focusGrow(this, 1.06f)
      setOnClickListener { onClick() }
    }

  /** Round icon button (play / ±10 s). */
  private fun circleButton(kind: Int, sizeDp: Int, desc: String, onClick: () -> Unit): ImageView =
    ImageView(this).apply {
      id = View.generateViewId()
      setImageDrawable(Glyph(kind))
      contentDescription = desc
      scaleType = ImageView.ScaleType.FIT_CENTER
      val pad = dp(sizeDp / 5)
      setPadding(pad, pad, pad, pad)
      isFocusable = true
      isClickable = true
      background = states(
        oval(ACCENT, Color.WHITE, 2),
        oval(ACCENT_DIM),
        oval(Color.argb(110, 0, 0, 0)),
      )
      focusGrow(this, 1.1f)
      setOnClickListener { onClick() }
    }

  private fun buildUi() {
    val match = FrameLayout.LayoutParams.MATCH_PARENT
    val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
    val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

    playerView = PlayerView(this).apply {
      useController = false
      setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
      keepScreenOn = true
      isFocusable = false
      setBackgroundColor(Color.BLACK)
    }
    root.addView(playerView, FrameLayout.LayoutParams(match, match))

    // Picture settings: a black layer dims, a faint white one lifts dark scenes.
    dimOverlay = View(this).apply {
      setBackgroundColor(Color.BLACK)
      alpha = 0f
    }
    root.addView(dimOverlay, FrameLayout.LayoutParams(match, match))
    washOverlay = View(this).apply {
      setBackgroundColor(Color.WHITE)
      alpha = DARK_SCENE_WASH
      visibility = View.GONE
    }
    root.addView(washOverlay, FrameLayout.LayoutParams(match, match))

    // A tap on the picture shows / hides the controls.
    val tapLayer = View(this).apply {
      isFocusable = false
      isClickable = true
      setOnClickListener { if (controlsVisible()) hideControls() else showControls(focus = false) }
    }
    root.addView(tapLayer, FrameLayout.LayoutParams(match, match))

    infoLayer = buildInfoLayer()
    root.addView(infoLayer, FrameLayout.LayoutParams(match, match))

    controls = buildControls()
    root.addView(controls, FrameLayout.LayoutParams(match, match))

    val side = if (isTv) dp(48) else dp(24)
    skipBtn = pill("Girişi atla") { skipIntro() }.apply { visibility = View.GONE }
    root.addView(
      skipBtn,
      FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.END).apply { setMargins(side, side, side, dp(40)) },
    )

    nextCard = buildNextCard()
    root.addView(
      nextCard,
      FrameLayout.LayoutParams(dp(320), wrap, Gravity.BOTTOM or Gravity.END).apply { setMargins(side, side, side, dp(40)) },
    )

    panelRoot = FrameLayout(this).apply {
      setBackgroundColor(Color.argb(150, 0, 0, 0))
      visibility = View.GONE
      isClickable = true
      setOnClickListener { closePanel() }
    }
    panelCard = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = rounded(Color.argb(242, 22, 22, 24), 16, Color.argb(60, 255, 255, 255), 1)
      setPadding(dp(20), dp(16), dp(20), dp(16))
      isClickable = true
    }
    panelRoot.addView(
      panelCard,
      FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER).apply { setMargins(dp(24), dp(24), dp(24), dp(24)) },
    )
    root.addView(panelRoot, FrameLayout.LayoutParams(match, match))

    // Phones with a notch: keep the controls out of the cutout.
    ViewCompat.setOnApplyWindowInsetsListener(controls) { v, insets ->
      val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
      v.setPadding(cut.left, cut.top, cut.right, cut.bottom)
      insets
    }
    setContentView(root)
  }

  private fun buildInfoLayer(): FrameLayout {
    val layer = FrameLayout(this).apply {
      setBackgroundColor(Color.argb(175, 0, 0, 0))
      visibility = View.GONE
      isClickable = true
      setOnClickListener {
        hideInfo()
        showControls(focus = false)
      }
    }
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    box.addView(label("Duraklatıldı", 14f, Color.argb(190, 255, 255, 255)))
    box.addView(
      label(heading, 32f, bold = true).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = dp(620)
        setPadding(0, dp(6), 0, dp(4))
      },
    )
    if (subtitleLine.isNotBlank()) box.addView(label(subtitleLine, 18f, Color.argb(225, 255, 255, 255)))
    if (description.isNotBlank()) {
      box.addView(
        label(description, 15f, Color.argb(205, 255, 255, 255)).apply {
          maxLines = 4
          ellipsize = TextUtils.TruncateAt.END
          maxWidth = dp(560)
          setLineSpacing(0f, 1.15f)
          setPadding(0, dp(12), 0, 0)
        },
      )
    }
    val side = if (isTv) dp(64) else dp(36)
    layer.addView(
      box,
      FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START)
        .apply { setMargins(side, side, side, if (isTv) dp(64) else dp(40)) },
    )
    return layer
  }

  private fun buildControls(): FrameLayout {
    val match = FrameLayout.LayoutParams.MATCH_PARENT
    val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
    val layer = FrameLayout(this).apply { visibility = View.GONE }

    // Top: a way out for touch screens (TVs use Back).
    if (!isTv) {
      val top = View(this).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(150, 0, 0, 0), Color.TRANSPARENT))
      }
      layer.addView(top, FrameLayout.LayoutParams(match, dp(96), Gravity.TOP))
      val back = pill("‹  Geri") { finish() }
      layer.addView(back, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START).apply { setMargins(dp(16), dp(16), dp(16), dp(16)) })
    }

    // Middle: −10 s, play / pause, +10 s.
    rewindBtn = circleButton(Glyph.BACK10, 64, "10 saniye geri") { seekBy(-SEEK_MS) }
    playBtn = circleButton(Glyph.PAUSE, 88, "Duraklat") { togglePlay() }
    forwardBtn = circleButton(Glyph.FORWARD10, 64, "10 saniye ileri") { seekBy(SEEK_MS) }
    val centre = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      addView(rewindBtn, LinearLayout.LayoutParams(dp(64), dp(64)))
      addView(playBtn, LinearLayout.LayoutParams(dp(88), dp(88)).apply { setMargins(dp(40), 0, dp(40), 0) })
      addView(forwardBtn, LinearLayout.LayoutParams(dp(64), dp(64)))
    }
    layer.addView(centre, FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER))

    // Bottom: title, seek bar, buttons.
    val side = if (isTv) dp(48) else dp(24)
    bottomBar = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = GradientDrawable(
        GradientDrawable.Orientation.BOTTOM_TOP,
        intArrayOf(Color.argb(235, 0, 0, 0), Color.argb(150, 0, 0, 0), Color.TRANSPARENT),
      )
      setPadding(side, if (isTv) dp(56) else dp(36), side, if (isTv) dp(28) else dp(12))
    }
    bottomBar.addView(
      label(heading, 20f, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
      },
    )
    if (subtitleLine.isNotBlank()) {
      bottomBar.addView(
        label(subtitleLine, 14f, Color.argb(205, 255, 255, 255)).apply {
          maxLines = 1
          ellipsize = TextUtils.TruncateAt.END
        },
      )
    }

    posText = label("0:00", 13f).apply { minWidth = dp(56) }
    durText = label("0:00", 13f).apply {
      minWidth = dp(56)
      gravity = Gravity.END
    }
    seekBar = SeekBar(this).apply {
      id = View.generateViewId()
      max = 0
      keyProgressIncrement = SEEK_STEP_S
      isFocusable = true
      progressTintList = ColorStateList.valueOf(ACCENT_LIGHT)
      thumbTintList = ColorStateList.valueOf(ACCENT_LIGHT)
      progressBackgroundTintList = ColorStateList.valueOf(Color.argb(90, 255, 255, 255))
      secondaryProgressTintList = ColorStateList.valueOf(Color.argb(150, 255, 255, 255))
      setOnFocusChangeListener { _, focused ->
        thumbTintList = ColorStateList.valueOf(if (focused) Color.WHITE else ACCENT_LIGHT)
        animate().scaleY(if (focused) 1.4f else 1f).setDuration(120).start()
      }
      // OK on the seek bar (remote) plays / pauses; touch drags never click.
      setOnClickListener { togglePlay() }
      setOnSeekBarChangeListener(
        object : SeekBar.OnSeekBarChangeListener {
          override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser) return
            posText.text = formatTime(progress * 1000L)
            pendingSeekMs = progress * 1000L
            ui.removeCallbacks(seekCommit)
            if (!dragging) ui.postDelayed(seekCommit, SEEK_DEBOUNCE_MS)
            scheduleHide()
          }

          override fun onStartTrackingTouch(bar: SeekBar) {
            dragging = true
            ui.removeCallbacks(hideRunnable)
          }

          override fun onStopTrackingTouch(bar: SeekBar) {
            dragging = false
            ui.removeCallbacks(seekCommit)
            pendingSeekMs = null
            player?.seekTo(bar.progress * 1000L)
            scheduleHide()
          }
        },
      )
    }
    seekRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(0, dp(6), 0, dp(2))
      addView(posText)
      addView(seekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      addView(durText)
    }
    bottomBar.addView(seekRow)

    avBtn = pill("Ses ve altyazı") { openAvPanel(avBtn) }.apply { id = View.generateViewId() }
    speedBtn = pill("Hız ${speedText(speed)}") { openSpeedPanel() }
    listBtn = pill("Listeye ekle") { openListsPanel() }
    settingsBtn = pill("Ayarlar") { openSettingsPanel() }
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      clipChildren = false
      setPadding(dp(4), dp(8), dp(4), dp(6))
    }
    val gap = dp(10)
    fun addButton(b: View) = row.addView(
      b,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap },
    )
    addButton(avBtn)
    addButton(speedBtn)
    if (lists.isNotEmpty()) addButton(listBtn) else listBtn.visibility = View.GONE
    addButton(settingsBtn)
    if (pipSupported) pipBtn = pill("Küçük ekran") { enterPip() }.also { addButton(it) }
    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    nextTitle?.let { nextBtn = pill("Sonraki bölüm") { goNext(auto = false) }.also { b -> row.addView(b) } }
    val scroller = HorizontalScrollView(this).apply {
      isFillViewport = true
      isHorizontalScrollBarEnabled = false
      clipChildren = false
      clipToPadding = false
      addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }
    bottomBar.addView(scroller)
    layer.addView(bottomBar, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))
    wireFocus(seekVisible = true)
    return layer
  }

  /** Up / Down between the three rows; the seek row is skipped while it is hidden (no duration yet / live). */
  private fun wireFocus(seekVisible: Boolean) {
    val bottomButtons = listOfNotNull(avBtn, speedBtn, listBtn, settingsBtn, pipBtn, nextBtn)
    for (b in listOf(rewindBtn, playBtn, forwardBtn)) b.nextFocusDownId = if (seekVisible) seekBar.id else avBtn.id
    seekBar.nextFocusUpId = playBtn.id
    seekBar.nextFocusDownId = avBtn.id
    for (b in bottomButtons) b.nextFocusUpId = if (seekVisible) seekBar.id else playBtn.id
  }

  private fun buildNextCard(): LinearLayout {
    val card = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = rounded(Color.argb(238, 22, 22, 24), 14, Color.argb(70, 255, 255, 255), 1)
      setPadding(dp(18), dp(14), dp(18), dp(14))
      visibility = View.GONE
      isClickable = true
    }
    card.addView(label("Sonraki bölüm", 13f, Color.argb(190, 255, 255, 255)))
    card.addView(
      label(nextTitle ?: "", 17f, bold = true).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(2), 0, dp(2))
      },
    )
    nextCardCount = label("", 13f, Color.argb(205, 255, 255, 255))
    card.addView(nextCardCount)
    nextPlayBtn = pill("Şimdi oynat") { goNext(auto = false) }
    val cancel = pill("İptal") { cancelNextCard() }
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      clipChildren = false
      setPadding(0, dp(12), 0, 0)
      addView(nextPlayBtn)
      addView(
        cancel,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) },
      )
    }
    card.addView(row)
    return card
  }

  /* ========================================================== controls */

  private fun controlsVisible(): Boolean = controls.visibility == View.VISIBLE
  private fun infoVisible(): Boolean = infoLayer.visibility == View.VISIBLE

  private fun showControls(focus: Boolean) {
    if (inPip || panelKind != null) return
    hideInfo()
    if (!controlsVisible()) {
      controls.alpha = 0f
      controls.visibility = View.VISIBLE
      controls.animate().alpha(1f).setDuration(160).start()
      // Subtitles move up, out of the bottom bar's way.
      playerView.subtitleView?.setBottomPaddingFraction(0.3f)
    }
    refreshControls()
    if (focus && !controls.hasFocus()) playBtn.requestFocus()
    syncFloating()
    controls.post { syncFloating() }
    scheduleHide()
  }

  private fun hideControls() {
    ui.removeCallbacks(hideRunnable)
    if (!controlsVisible()) return
    controls.visibility = View.GONE
    playerView.subtitleView?.setBottomPaddingFraction(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION)
    syncFloating()
  }

  /** Hides the controls after a few seconds of playback (not while paused: the info screen takes over then). */
  private fun scheduleHide() {
    ui.removeCallbacks(hideRunnable)
    ui.postDelayed(hideRunnable, HIDE_AFTER_MS)
  }

  private fun refreshControls() {
    val exo = player ?: return
    updatePlayIcon()
    val duration = exo.duration
    val known = duration != C.TIME_UNSET && duration > 0
    val wasVisible = seekRow.visibility == View.VISIBLE
    seekRow.visibility = if (known) View.VISIBLE else View.GONE
    if (wasVisible != known) wireFocus(known)
    if (known && pendingSeekMs == null && !dragging) {
      val max = (duration / 1000).toInt()
      if (seekBar.max != max) {
        seekBar.max = max
        // setMax() recalculates the key step for long videos; the remote keeps 10 s steps.
        seekBar.keyProgressIncrement = SEEK_STEP_S
      }
      seekBar.progress = (exo.currentPosition / 1000).toInt()
      seekBar.secondaryProgress = (exo.bufferedPosition / 1000).toInt()
      posText.text = formatTime(exo.currentPosition)
      durText.text = formatTime(duration)
    }
    speedBtn.visibility = if (speedAvailable()) View.VISIBLE else View.GONE
  }

  private fun updatePlayIcon() {
    val exo = player ?: return
    val playing = exo.playWhenReady && exo.playbackState != Player.STATE_ENDED
    val kind = if (playing) Glyph.PAUSE else Glyph.PLAY
    if (kind == playIconKind) return
    playIconKind = kind
    playBtn.setImageDrawable(Glyph(kind))
    playBtn.contentDescription = if (playing) "Duraklat" else "Oynat"
  }

  /**
   * Skip-intro button and next-episode card float above the picture. The card
   * shows only while the controls are hidden (with them up, the "Sonraki bölüm"
   * button carries the countdown instead).
   */
  private fun syncFloating() {
    val free = panelKind == null && !infoVisible() && !inPip
    nextCard.visibility = if (cardState == CARD_COUNTING && free && !controlsVisible()) View.VISIBLE else View.GONE
    skipBtn.visibility = if (inIntro && free) View.VISIBLE else View.GONE
    val lift = if (controlsVisible()) (bottomBar.height - dp(24)).coerceAtLeast(0).toFloat() else 0f
    skipBtn.translationY = -lift
    // With the controls hidden, the remote lands on the card / skip button.
    if (!controlsVisible() && free) {
      if (nextCard.visibility == View.VISIBLE) {
        if (!nextCard.hasFocus()) nextPlayBtn.requestFocus()
      } else if (skipBtn.visibility == View.VISIBLE && !skipBtn.hasFocus()) {
        skipBtn.requestFocus()
      }
    }
  }

  private fun tick() {
    val exo = player ?: return
    if (controlsVisible()) refreshControls()
    val position = exo.currentPosition
    val mark = intro
    val nowInIntro = mark != null && position >= mark.first && position < mark.second - 1_000
    if (nowInIntro != inIntro) {
      inIntro = nowInIntro
      syncFloating()
    }
    // Last 30 s of an episode: count down to the next one (seeking back out of them drops the countdown).
    val duration = exo.duration
    if (nextTitle == null || duration == C.TIME_UNSET || duration <= MIN_EPISODE_MS) return
    val remaining = duration - position
    if (cardState == CARD_IDLE && exo.isPlaying && remaining <= NEXT_CARD_LEAD_MS) {
      startNextCard()
    } else if (cardState == CARD_COUNTING && exo.playbackState != Player.STATE_ENDED && remaining > NEXT_CARD_LEAD_MS + 3_000) {
      ui.removeCallbacks(cardTick)
      cardState = CARD_IDLE
      nextBtn?.text = "Sonraki bölüm"
      syncFloating()
    }
  }

  private fun togglePlay() {
    val exo = player ?: return
    when {
      exo.playbackState == Player.STATE_ENDED -> {
        exo.seekTo(0)
        exo.play()
      }
      exo.playWhenReady -> exo.pause()
      else -> exo.play()
    }
  }

  private fun seekBy(deltaMs: Long) {
    val exo = player ?: return
    var target = exo.currentPosition + deltaMs
    val duration = exo.duration
    if (duration != C.TIME_UNSET && duration > 0) target = target.coerceAtMost(duration - 500)
    exo.seekTo(target.coerceAtLeast(0))
    if (controlsVisible()) refreshControls()
  }

  private fun skipIntro() {
    val mark = intro ?: return
    player?.seekTo(mark.second)
    inIntro = false
    syncFloating()
  }

  private fun speedAvailable(): Boolean =
    contentType != "live" && player?.isCurrentMediaItemLive != true

  /* ========================================================= info screen */

  /** Paused for a while: the picture dims and the title, episode and summary come up. */
  private fun schedulePauseInfo() {
    ui.removeCallbacks(infoRunnable)
    val exo = player ?: return
    if (exo.playWhenReady) {
      if (infoVisible()) hideInfo()
      return
    }
    val state = exo.playbackState
    if (state == Player.STATE_READY || state == Player.STATE_BUFFERING) ui.postDelayed(infoRunnable, INFO_AFTER_MS)
  }

  private fun maybeShowInfo() {
    val exo = player ?: return
    if (exo.playWhenReady || inPip || panelKind != null || cardState == CARD_COUNTING || dragging) return
    if (exo.playbackState != Player.STATE_READY && exo.playbackState != Player.STATE_BUFFERING) return
    hideControls()
    infoLayer.alpha = 0f
    infoLayer.visibility = View.VISIBLE
    infoLayer.animate().alpha(1f).setDuration(400).start()
    syncFloating()
  }

  private fun hideInfo() {
    if (!infoVisible()) return
    infoLayer.visibility = View.GONE
    syncFloating()
  }

  /* ======================================================= next episode */

  private fun startNextCard() {
    if (nextTitle == null || cardState != CARD_IDLE || inPip) return
    cardState = CARD_COUNTING
    cardCountdown = NEXT_COUNTDOWN_S
    hideInfo()
    syncFloating()
    ui.removeCallbacks(cardTick)
    ui.post(cardTick)
  }

  private fun cancelNextCard() {
    if (cardState != CARD_COUNTING) return
    ui.removeCallbacks(cardTick)
    cardState = CARD_CANCELLED
    nextBtn?.text = "Sonraki bölüm"
    syncFloating()
    if (player?.playbackState == Player.STATE_ENDED) showControls(focus = true)
  }

  /** Hands over to the page, which opens the next episode in a new player. */
  private fun goNext(auto: Boolean) {
    if (nextTitle == null || isFinishing) return
    ui.removeCallbacks(cardTick)
    reportProgress()
    Toast.makeText(this, "Sonraki bölüm açılıyor: $nextTitle", Toast.LENGTH_SHORT).show()
    MainActivity.requestNext(if (auto) autoAdvances + 1 else 0)
    finish()
  }

  private fun onEnded() {
    reportProgress()
    if (inPip) return
    when {
      nextTitle != null && cardState == CARD_IDLE -> startNextCard()
      cardState != CARD_COUNTING -> showControls(focus = true)
    }
  }

  private fun showStillWatching() {
    openPanel(PANEL_STILL, null, "Hâlâ izliyor musun?", wide = false) {
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(
          label("Üst üste birkaç bölüm kendiliğinden açıldı. İzlemeye devam edelim mi?", 15f, Color.argb(215, 255, 255, 255)).apply {
            setPadding(dp(4), 0, dp(4), dp(14))
          },
        )
        val go = pill("Devam et") {
          autoAdvances = 0
          closePanel()
          player?.play()
        }
        val quit = pill("Çık") { finish() }
        addView(
          LinearLayout(this@PlayerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            addView(go)
            addView(
              quit,
              LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) },
            )
          },
        )
      }
    }
  }

  /* ============================================================= panels */

  private fun openPanel(kind: String, opener: View?, heading: String, wide: Boolean, build: () -> View) {
    if (inPip) return
    panelKind = kind
    panelTitle = heading
    panelWide = wide
    panelBuilder = build
    panelOpener = opener
    hideControls()
    hideInfo()
    ui.removeCallbacks(infoRunnable)
    panelRoot.visibility = View.VISIBLE
    renderPanel(null)
    syncFloating()
  }

  private fun renderPanel(focusTag: String?) {
    val build = panelBuilder ?: return
    panelCard.removeAllViews()
    val cardWidth = minOf(resources.displayMetrics.widthPixels - dp(48), dp(if (panelWide) 720 else 400))
    val params = panelCard.layoutParams as FrameLayout.LayoutParams
    params.width = cardWidth
    panelCard.layoutParams = params
    panelCard.addView(label(panelTitle, 20f, bold = true).apply { setPadding(dp(4), 0, dp(4), dp(10)) })
    panelCard.addView(build(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    val target = focusTag?.let { panelCard.findViewWithTag<View>(it) } ?: findSelected(panelCard)
    if (target == null || !target.requestFocus()) panelCard.requestFocus()
  }

  /** Re-draws the open panel, keeping the remote on the same row. */
  private fun refreshPanel() {
    if (panelKind == null) return
    renderPanel(currentFocus?.tag as? String)
  }

  private fun closePanel(restoreControls: Boolean = true) {
    if (panelKind == null) return
    val opener = panelOpener
    panelKind = null
    panelBuilder = null
    panelOpener = null
    panelCard.removeAllViews()
    panelRoot.visibility = View.GONE
    if (restoreControls) {
      showControls(focus = opener == null)
      if (opener != null && opener.visibility == View.VISIBLE && !opener.requestFocus()) playBtn.requestFocus()
    } else {
      syncFloating()
    }
    schedulePauseInfo()
  }

  private fun findSelected(view: View): View? {
    if (view.isSelected && view.isFocusable) return view
    if (view is ViewGroup) {
      for (i in 0 until view.childCount) findSelected(view.getChildAt(i))?.let { return it }
    }
    return null
  }

  private fun header(text: String): TextView =
    label(text, 13f, Color.argb(170, 255, 255, 255), bold = true).apply {
      letterSpacing = 0.04f
      setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
      setPadding(dp(14), dp(12), dp(14), dp(6))
    }

  private fun hint(text: String): TextView =
    label(text, 12f, Color.argb(150, 255, 255, 255)).apply {
      setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
      setPadding(dp(42), 0, dp(14), dp(6))
    }

  /** One choice in a panel; the selected one carries a check mark and is where the remote starts. */
  private fun optionRow(text: String, selected: Boolean, key: String, onClick: () -> Unit): TextView =
    TextView(this).apply {
      this.text = text
      tag = key
      isSelected = selected
      setTextColor(if (selected) Color.WHITE else Color.argb(215, 255, 255, 255))
      typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
      maxLines = 2
      ellipsize = TextUtils.TruncateAt.END
      setPadding(dp(14), dp(10), dp(14), dp(10))
      val mark: Drawable = if (selected) Glyph(Glyph.CHECK) else GradientDrawable().apply { setColor(Color.TRANSPARENT) }
      mark.setBounds(0, 0, dp(18), dp(18))
      setCompoundDrawablesRelative(mark, null, null, null)
      compoundDrawablePadding = dp(10)
      isFocusable = true
      isClickable = true
      background = states(rounded(ACCENT, 10), rounded(ACCENT_DIM, 10), rounded(Color.TRANSPARENT, 10))
      setOnClickListener { onClick() }
    }

  private fun column(views: List<View>): ScrollView =
    ScrollView(this).apply {
      isVerticalScrollBarEnabled = false
      val inner = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
      for (v in views) inner.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
      addView(inner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

  private fun twoColumns(left: List<View>, right: List<View>): LinearLayout {
    val divider = View(this).apply { setBackgroundColor(Color.argb(40, 255, 255, 255)) }
    return LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      addView(column(left), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      addView(divider, LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT).apply { setMargins(dp(10), dp(8), dp(10), dp(8)) })
      addView(column(right), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }
  }

  /* --------------------------------------------- Ses ve altyazı paneli */

  private fun openAvPanel(opener: View?) {
    openPanel(PANEL_AV, opener ?: avBtn, "Ses ve altyazı", wide = true) { buildAvPanel() }
  }

  private fun buildAvPanel(): View {
    val left = mutableListOf<View>()
    if (sources.size > 1) {
      left += header("Kaynak")
      sources.forEachIndexed { i, s ->
        left += optionRow(s.label.ifBlank { "Kaynak ${i + 1}" }, i == index, "src:$i") { switchSource(i) }
      }
    }
    val audio = trackChoices(C.TRACK_TYPE_AUDIO)
    left += header("Ses")
    if (audio.isEmpty()) {
      left += optionRow("Varsayılan", true, "audio:default") {}
    } else {
      for (c in audio) left += optionRow(c.label, c.selected, c.key) { selectTrack(C.TRACK_TYPE_AUDIO, c) }
    }

    val right = mutableListOf<View>(header("Altyazı"))
    val textSelected = player?.currentTracks?.isTypeSelected(C.TRACK_TYPE_TEXT) == true
    right += optionRow("Kapalı", !textSelected, "text:off") { selectTrack(C.TRACK_TYPE_TEXT, null) }
    for (c in trackChoices(C.TRACK_TYPE_TEXT)) right += optionRow(c.label, c.selected, c.key) { selectTrack(C.TRACK_TYPE_TEXT, c) }
    return twoColumns(left, right)
  }

  /** Lets the user pick another source; playback continues from the same second. */
  private fun switchSource(i: Int) {
    val exo = player ?: return
    closePanel()
    if (i == index) return
    startIndexForRefresh = i
    play(i, exo.currentPosition)
  }

  /** The stream's tracks of one type; HLS often lists the same language more than once, shown once here. */
  private fun trackChoices(type: Int): List<TrackChoice> {
    val exo = player ?: return emptyList()
    val out = mutableListOf<TrackChoice>()
    val seen = HashMap<String, Int>()
    val prefix = if (type == C.TRACK_TYPE_AUDIO) "a" else "t"
    exo.currentTracks.groups.forEachIndexed { g, group ->
      if (group.type != type) return@forEachIndexed
      for (t in 0 until group.length) {
        if (!group.isTrackSupported(t)) continue
        val name = trackLabel(group.getTrackFormat(t), type, out.size + 1)
        val selected = group.isTrackSelected(t)
        val at = seen[name]
        if (at != null) {
          if (selected && !out[at].selected) out[at] = TrackChoice(out[at].key, name, true, group, t)
          continue
        }
        seen[name] = out.size
        out += TrackChoice("$prefix:$g:$t", name, selected, group, t)
      }
    }
    return out
  }

  private fun trackLabel(format: Format, type: Int, n: Int): String {
    val tr = Locale.forLanguageTag("tr")
    val language = format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }
    val languageName = language
      ?.let { Locale.forLanguageTag(it).getDisplayLanguage(tr) }
      ?.takeIf { it.isNotBlank() }
      ?.replaceFirstChar { it.titlecase(tr) }
    val base = format.label?.takeIf { it.isNotBlank() } ?: languageName ?: if (type == C.TRACK_TYPE_AUDIO) "Ses $n" else "Altyazı $n"
    return if (type == C.TRACK_TYPE_AUDIO && format.channelCount >= 6) "$base · 5.1" else base
  }

  private fun selectTrack(type: Int, choice: TrackChoice?) {
    val exo = player ?: return
    val group = choice?.group
    val trackIndex = choice?.trackIndex ?: 0
    val builder = exo.trackSelectionParameters.buildUpon()
    if (group == null) {
      builder.clearOverridesOfType(type).setTrackTypeDisabled(type, true)
    } else {
      builder.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
    }
    exo.trackSelectionParameters = builder.build()
    refreshPanel()
  }

  /* ------------------------------------------------------- hız paneli */

  private fun openSpeedPanel() {
    openPanel(PANEL_SPEED, speedBtn, "Oynatma hızı", wide = false) {
      column(RATES.map { r -> optionRow(if (r == 1f) "Normal" else speedText(r), r == speed, "speed:$r") { setSpeed(r) } })
    }
  }

  private fun setSpeed(rate: Float) {
    speed = rate
    player?.setPlaybackSpeed(rate)
    speedBtn.text = "Hız ${speedText(rate)}"
    MainActivity.reportRate(rate)
    closePanel()
  }

  /* ------------------------------------------------------ liste paneli */

  private fun openListsPanel() {
    openPanel(PANEL_LISTS, listBtn, "Listeye ekle", wide = false) {
      column(lists.map { l -> optionRow(l.name, l.contains, "list:${l.id}") { toggleList(l) } })
    }
  }

  private fun toggleList(list: ListRef) {
    list.contains = !list.contains
    MainActivity.toggleList(list.id)
    val message = if (list.contains) "“${list.name}” listesine eklendi" else "“${list.name}” listesinden çıkarıldı"
    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    refreshPanel()
  }

  /* ---------------------------------------------------- ayarlar paneli */

  private fun openSettingsPanel() {
    openPanel(PANEL_SETTINGS, settingsBtn, "Ayarlar", wide = true) { buildSettingsPanel() }
  }

  private fun buildSettingsPanel(): View {
    val left = mutableListOf<View>(header("Ses yükseltme"))
    for (b in BOOSTS) left += optionRow(if (b == 100) "Normal" else "%$b", boost == b, "boost:$b") { setBoost(b) }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      left += header("Gece modu")
      left += optionRow("Gece modu", night, "night") { setNight(!night) }
      left += hint("Ani patlamaları kısar, konuşmaları öne çıkarır.")
    }
    val right = mutableListOf<View>(header("Parlaklık"))
    for (v in BRIGHTNESS_LEVELS) right += optionRow(if (v == 100) "Normal" else "%$v", brightness == v, "bright:$v") { setBrightness(v) }
    right += header("Görüntü")
    right += optionRow("Karanlık sahne", darkScene, "dark") { setDarkScene(!darkScene) }
    right += hint("Karanlık sahnelerde ayrıntıyı açar.")
    right += optionRow("Ekran görüntüsü al", false, "shot") {
      closePanel(restoreControls = false)
      takeScreenshot()
    }
    return twoColumns(left, right)
  }

  private fun setBoost(value: Int) {
    boost = value
    prefs.edit().putInt(PREF_BOOST, value).apply()
    applyAudioEffects()
    refreshPanel()
  }

  private fun setNight(on: Boolean) {
    night = on
    prefs.edit().putBoolean(PREF_NIGHT, on).apply()
    applyAudioEffects()
    refreshPanel()
  }

  private fun setBrightness(value: Int) {
    brightness = value
    prefs.edit().putInt(PREF_BRIGHTNESS, value).apply()
    applyPicture()
    refreshPanel()
  }

  private fun setDarkScene(on: Boolean) {
    darkScene = on
    prefs.edit().putBoolean(PREF_DARK_SCENE, on).apply()
    applyPicture()
    refreshPanel()
  }

  /** Brightness is a black layer over the video; "Karanlık sahne" lifts the blacks (and, on phones, the backlight). */
  private fun applyPicture() {
    dimOverlay.alpha = (100 - brightness) / 100f
    washOverlay.visibility = if (darkScene) View.VISIBLE else View.GONE
    if (!isTv) {
      val attrs = window.attributes
      attrs.screenBrightness = if (darkScene) 1f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
      window.attributes = attrs
    }
  }

  /* ======================================================= audio effects */

  /** Volume boost (LoudnessEnhancer) and night mode (DynamicsProcessing, Android 9+) on the player's audio session. */
  private fun applyAudioEffects() {
    val exo = player ?: return
    releaseEffects()
    val session = exo.audioSessionId
    if (session == C.AUDIO_SESSION_ID_UNSET) return
    if (boost > 100) {
      val gainMb = (2000 * log10(boost / 100.0)).roundToInt()
      loudness = runCatching {
        LoudnessEnhancer(session).apply {
          setTargetGain(gainMb)
          setEnabled(true)
        }
      }.getOrNull()
      if (loudness == null) Toast.makeText(this, "Ses yükseltme bu cihazda çalışmıyor.", Toast.LENGTH_SHORT).show()
    }
    if (night && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      nightFx = runCatching { createNightMode(session) }.getOrNull()
      if (nightFx == null) Toast.makeText(this, "Gece modu bu cihazda çalışmıyor.", Toast.LENGTH_SHORT).show()
    }
  }

  /** A gentle compressor with make-up gain plus a limiter: loud scenes come down, quiet speech comes up. */
  @RequiresApi(Build.VERSION_CODES.P)
  private fun createNightMode(session: Int): AudioEffect {
    val band = DynamicsProcessing.MbcBand(
      true, // enabled
      20_000f, // cutoff (Hz): one band over everything
      5f, // attack (ms)
      150f, // release (ms)
      4f, // ratio
      -30f, // threshold (dB)
      6f, // knee width (dB)
      -90f, // noise gate threshold (dB)
      1f, // expander ratio
      0f, // pre-gain (dB)
      9f, // post-gain (dB)
    )
    val mbc = DynamicsProcessing.Mbc(true, true, 1)
    mbc.setBand(0, band)
    val limiter = DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -2f, 0f)
    val config = DynamicsProcessing.Config.Builder(
      DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
      2, // channels
      false, // pre-EQ in use
      1,
      true, // multi-band compressor in use
      1,
      false, // post-EQ in use
      1,
      true, // limiter in use
    )
      .setMbcAllChannelsTo(mbc)
      .setLimiterAllChannelsTo(limiter)
      .build()
    val effect = DynamicsProcessing(0, session, config)
    effect.setEnabled(true)
    return effect
  }

  private fun releaseEffects() {
    runCatching { loudness?.release() }
    loudness = null
    runCatching { nightFx?.release() }
    nightFx = null
  }

  /* ========================================================= screenshot */

  /** Copies the current frame of the video surface (no controls) and saves it to Pictures (Android 10+). */
  private fun takeScreenshot() {
    val exo = player ?: return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      Toast.makeText(this, "Ekran görüntüsünü kaydetmek için Android 10 ya da üstü gerekiyor.", Toast.LENGTH_LONG).show()
      return
    }
    val surface = playerView.videoSurfaceView as? SurfaceView
    if (surface == null || !surface.holder.surface.isValid) {
      Toast.makeText(this, "Ekran görüntüsü alınamadı.", Toast.LENGTH_SHORT).show()
      return
    }
    val size: VideoSize = exo.videoSize
    val width = if (size.width > 0) (size.width * size.pixelWidthHeightRatio).roundToInt() else surface.width
    val height = if (size.height > 0) size.height else surface.height
    if (width <= 0 || height <= 0) {
      Toast.makeText(this, "Ekran görüntüsü alınamadı.", Toast.LENGTH_SHORT).show()
      return
    }
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    PixelCopy.request(
      surface,
      bitmap,
      { result ->
        if (result == PixelCopy.SUCCESS) {
          saveScreenshot(bitmap)
        } else {
          bitmap.recycle()
          Toast.makeText(this, "Ekran görüntüsü alınamadı.", Toast.LENGTH_SHORT).show()
        }
      },
      ui,
    )
  }

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun saveScreenshot(bitmap: Bitmap) {
    val resolver = contentResolver
    Thread {
      val saved = runCatching {
        val values = ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, "ozgurceizle-${System.currentTimeMillis()}.jpg")
          put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
          put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Özgürce İzle")
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("insert failed")
        val written = resolver.openOutputStream(uri)?.use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out) } ?: false
        if (!written) {
          resolver.delete(uri, null, null)
          error("write failed")
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
      }.isSuccess
      bitmap.recycle()
      runOnUiThread {
        val message = if (saved) "Ekran görüntüsü Resimler klasörüne kaydedildi." else "Ekran görüntüsü kaydedilemedi."
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
      }
    }.start()
  }

  /* ============================================================== PiP */

  @RequiresApi(Build.VERSION_CODES.O)
  private fun pipParams(): PictureInPictureParams {
    val builder = PictureInPictureParams.Builder().setAspectRatio(pipRatio())
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      // Gesture navigation: going home while playing slides straight into PiP.
      builder.setAutoEnterEnabled(player?.isPlaying == true)
      builder.setSeamlessResizeEnabled(true)
    }
    return builder.build()
  }

  /** The video's own shape, within what the system allows (between 1:2.39 and 2.39:1). */
  private fun pipRatio(): Rational {
    val size = player?.videoSize ?: return Rational(16, 9)
    if (size.width <= 0 || size.height <= 0) return Rational(16, 9)
    val width = (size.width * size.pixelWidthHeightRatio).roundToInt().coerceAtLeast(1)
    val ratio = width.toFloat() / size.height
    return when {
      ratio > 2.39f -> Rational(239, 100)
      ratio < 1 / 2.39f -> Rational(100, 239)
      else -> Rational(width, size.height)
    }
  }

  private fun updatePipParams() {
    if (!pipSupported || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    runCatching { setPictureInPictureParams(pipParams()) }
  }

  private fun enterPip() {
    if (!pipSupported || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    runCatching { enterPictureInPictureMode(pipParams()) }
  }

  override fun onUserLeaveHint() {
    super.onUserLeaveHint()
    // Android 8–11: Home while playing → PiP. On 12+ auto-enter (pipParams) does it.
    if (pipSupported && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
      player?.isPlaying == true && panelKind == null
    ) {
      enterPip()
    }
  }

  override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
    super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
    inPip = isInPictureInPictureMode
    if (isInPictureInPictureMode) {
      closePanel(restoreControls = false)
      hideControls()
      hideInfo()
      cancelNextCard()
      ui.removeCallbacks(infoRunnable)
    } else {
      // Closed with the window's ✕: the activity is already stopped.
      if (lifecycle.currentState == Lifecycle.State.CREATED) {
        finish()
        return
      }
      hideSystemBars()
    }
    syncFloating()
  }

  /* ============================================================ player */

  private fun parseSources(arr: JSONArray?): List<Source> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
      val o = arr.optJSONObject(i) ?: return@mapNotNull null
      val url = o.optString("url")
      if (url.isBlank()) return@mapNotNull null
      val subs = o.optJSONArray("subtitles")?.let { s ->
        (0 until s.length()).mapNotNull { j ->
          val t = s.optJSONObject(j) ?: return@mapNotNull null
          if (t.optString("url").isBlank()) null
          else Subtitle(t.optString("url"), t.optString("label"), t.optString("language"), t.optBoolean("default"))
        }
      } ?: emptyList()
      Source(o.optString("label"), url, o.optBoolean("isHls"), subs)
    }
  }

  private fun parseLists(arr: JSONArray?): List<ListRef> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
      val o = arr.optJSONObject(i) ?: return@mapNotNull null
      val id = o.optString("id")
      if (id.isBlank()) null else ListRef(id, o.optString("name").ifBlank { "Liste" }, o.optBoolean("contains"))
    }
  }

  private fun createPlayer() {
    // Generous buffer: the proxy reads ahead too, so playback rides out slow CDN moments.
    val loadControl = DefaultLoadControl.Builder()
      .setBufferDurationsMs(30_000, 120_000, 1_500, 3_000)
      .build()
    val http = DefaultHttpDataSource.Factory()
      .setAllowCrossProtocolRedirects(true)
      .setConnectTimeoutMs(15_000)
      .setReadTimeoutMs(30_000)
    val exo = ExoPlayer.Builder(this)
      .setLoadControl(loadControl)
      .setMediaSourceFactory(DefaultMediaSourceFactory(http))
      .setSeekBackIncrementMs(SEEK_MS)
      .setSeekForwardIncrementMs(SEEK_MS)
      .build()
    // A height cap keeps weak phone connections on a lighter stream. When a
    // stream offers nothing under the cap, ExoPlayer still plays the lowest one.
    val params = exo.trackSelectionParameters.buildUpon()
      .setPreferredAudioLanguages("tr")
      .setPreferredTextLanguages("tr")
    if (maxHeight > 0) params.setMaxVideoSize(Int.MAX_VALUE, maxHeight)
    exo.trackSelectionParameters = params.build()
    if (contentType != "live" && speed != 1f) exo.setPlaybackSpeed(speed)
    exo.addListener(
      object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) = recover(error)

        override fun onPlaybackStateChanged(playbackState: Int) {
          updatePlayIcon()
          schedulePauseInfo()
          if (playbackState == Player.STATE_ENDED) onEnded()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
          updatePlayIcon()
          schedulePauseInfo()
          if (!playWhenReady) ui.removeCallbacks(hideRunnable)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
          if (isPlaying && controlsVisible()) scheduleHide()
          updatePipParams()
        }

        override fun onTracksChanged(tracks: Tracks) {
          if (panelKind == PANEL_AV) refreshPanel()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
          updatePipParams()
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
          applyAudioEffects()
        }
      },
    )
    exo.playWhenReady = true
    playerView.player = exo
    player = exo
    applyAudioEffects()
  }

  private fun mediaItemFor(source: Source): MediaItem {
    val subtitleConfigs = source.subtitles.map { s ->
      MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
        .setMimeType(MimeTypes.TEXT_VTT)
        .setLanguage(s.language.ifBlank { null })
        .setLabel(s.label.ifBlank { s.language.uppercase() })
        .setSelectionFlags(if (s.isDefault) C.SELECTION_FLAG_DEFAULT else 0)
        .build()
    }
    return MediaItem.Builder()
      .setUri(source.url)
      .setMimeType(if (source.isHls) MimeTypes.APPLICATION_M3U8 else null)
      .setSubtitleConfigurations(subtitleConfigs)
      .setMediaMetadata(MediaMetadata.Builder().setTitle(videoTitle).setSubtitle(source.label).build())
      .build()
  }

  private fun play(i: Int, startMs: Long) {
    val exo = player ?: return
    index = i
    retriedSame = false
    // Track picks belong to the old stream's groups; the "subtitles off" choice stays.
    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
      .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
      .clearOverridesOfType(C.TRACK_TYPE_TEXT)
      .build()
    exo.setMediaItem(mediaItemFor(sources[i]), startMs.coerceAtLeast(0))
    exo.prepare()
    exo.play()
    if (controlsVisible()) refreshControls()
  }

  /** First a quiet retry of the same source (CDN hiccup), then the next source. */
  private fun recover(error: PlaybackException) {
    val exo = player ?: return
    val position = exo.currentPosition
    if (!retriedSame && error.errorCode in RETRYABLE) {
      retriedSame = true
      exo.prepare()
      exo.play()
      return
    }
    if (index + 1 < sources.size) {
      val next = sources[index + 1]
      Toast.makeText(this, "Kaynak açılamadı, “${next.label}” deneniyor…", Toast.LENGTH_SHORT).show()
      play(index + 1, position)
      return
    }
    // Long playback, then every source fails: the signed link expired (~1 h).
    // Ask the page for a fresh stream instead of giving up.
    if (position >= REFRESH_AFTER_MS && canRefresh) {
      Toast.makeText(this, "Bağlantı yenileniyor, kaldığın yerden devam edilecek…", Toast.LENGTH_SHORT).show()
      reportProgress()
      MainActivity.requestRefresh(position / 1000.0, startIndexForRefresh)
      finish()
      return
    }
    Toast.makeText(this, "Bu içerik için çalışan kaynak kalmadı.", Toast.LENGTH_LONG).show()
    finish()
  }

  /* ============================================================== input */

  /** Any key or touch: someone is watching (resets the automatic-advance count and the pause timer). */
  private fun markUserInput() {
    autoAdvances = 0
    schedulePauseInfo()
  }

  override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
    if (ev.actionMasked == MotionEvent.ACTION_DOWN) markUserInput()
    return super.dispatchTouchEvent(ev)
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    val code = event.keyCode
    // Back goes through the back dispatcher (handleBack), predictive back included.
    if (code == KeyEvent.KEYCODE_BACK || inPip || player == null) return super.dispatchKeyEvent(event)
    if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
    markUserInput()
    // Media keys work from anywhere.
    when (code) {
      KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
        togglePlay()
        return true
      }
      KeyEvent.KEYCODE_MEDIA_PLAY -> {
        player?.play()
        return true
      }
      KeyEvent.KEYCODE_MEDIA_PAUSE -> {
        player?.pause()
        return true
      }
      KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
        seekBy(SEEK_MS)
        return true
      }
      KeyEvent.KEYCODE_MEDIA_REWIND -> {
        seekBy(-SEEK_MS)
        return true
      }
      KeyEvent.KEYCODE_MEDIA_NEXT -> {
        if (nextTitle != null) goNext(auto = false)
        return true
      }
      KeyEvent.KEYCODE_MENU -> {
        if (panelKind == null) openAvPanel(null) else closePanel()
        return true
      }
    }
    if (panelKind != null) return super.dispatchKeyEvent(event)
    if (infoVisible()) {
      hideInfo()
      showControls(focus = true)
      return true
    }
    if (controlsVisible()) {
      scheduleHide()
      // Controls up but nothing focused yet (shown by a tap or on start): land on play / pause.
      if (code in DPAD_KEYS && !controls.hasFocus() && !skipBtn.hasFocus()) {
        playBtn.requestFocus()
        return true
      }
      return super.dispatchKeyEvent(event)
    }
    // Controls hidden.
    val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
    if (nextCard.visibility == View.VISIBLE &&
      (ok || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)
    ) {
      if (!nextCard.hasFocus()) nextPlayBtn.requestFocus()
      return super.dispatchKeyEvent(event)
    }
    if (skipBtn.visibility == View.VISIBLE && ok) {
      skipIntro()
      return true
    }
    when (code) {
      // Left / right seek right away and park the remote on the seek bar, so holding the key keeps seeking.
      KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
        seekBy(if (code == KeyEvent.KEYCODE_DPAD_LEFT) -SEEK_MS else SEEK_MS)
        showControls(focus = false)
        if (seekRow.visibility == View.VISIBLE) seekBar.requestFocus() else playBtn.requestFocus()
        return true
      }
      KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
      KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
        showControls(focus = true)
        return true
      }
    }
    return super.dispatchKeyEvent(event)
  }

  /** Back closes the topmost thing: panel, info screen, countdown, controls; then the player. */
  private fun handleBack() {
    markUserInput()
    when {
      panelKind != null -> closePanel()
      infoVisible() -> {
        hideInfo()
        showControls(focus = true)
      }
      cardState == CARD_COUNTING -> cancelNextCard()
      controlsVisible() -> hideControls()
      else -> finish()
    }
  }

  /* ========================================================= lifecycle */

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (hasFocus) hideSystemBars()
  }

  override fun onStart() {
    super.onStart()
    ui.removeCallbacks(reporter)
    ui.removeCallbacks(ticker)
    ui.postDelayed(reporter, REPORT_INTERVAL_MS)
    ui.post(ticker)
  }

  override fun onStop() {
    super.onStop()
    cancelNextCard()
    player?.pause()
    ui.removeCallbacks(reporter)
    ui.removeCallbacks(ticker)
    reportProgress()
  }

  /** Live streams and not-yet-loaded media have no duration and are not recorded. */
  private fun reportProgress() {
    val exo = player ?: return
    val duration = exo.duration
    if (duration == C.TIME_UNSET || duration <= 0) return
    MainActivity.reportProgress(exo.currentPosition / 1000.0, duration / 1000.0)
  }

  override fun onDestroy() {
    super.onDestroy()
    ui.removeCallbacksAndMessages(null)
    releaseEffects()
    player?.release()
    player = null
  }

  private fun hideSystemBars() {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    WindowInsetsControllerCompat(window, window.decorView).apply {
      hide(WindowInsetsCompat.Type.systemBars())
      systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
  }

  private fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
  }

  /** 1.25 → "1,25×" (Turkish decimal comma). */
  private fun speedText(rate: Float): String {
    val whole = rate.toInt()
    val number = if (rate == whole.toFloat()) whole.toString() else rate.toString().trimEnd('0').replace('.', ',')
    return "$number×"
  }

  companion object {
    const val EXTRA_PAYLOAD = "payload"
    private const val PREFS = "player"
    private const val PREF_BOOST = "boost"
    private const val PREF_NIGHT = "night"
    private const val PREF_BRIGHTNESS = "brightness"
    private const val PREF_DARK_SCENE = "darkScene"

    private const val PANEL_AV = "av"
    private const val PANEL_SPEED = "speed"
    private const val PANEL_LISTS = "lists"
    private const val PANEL_SETTINGS = "settings"
    private const val PANEL_STILL = "still"

    private const val CARD_IDLE = 0
    private const val CARD_COUNTING = 1
    private const val CARD_CANCELLED = 2

    private const val REPORT_INTERVAL_MS = 5_000L
    private const val TICK_MS = 500L
    private const val REFRESH_AFTER_MS = 60_000L
    private const val SEEK_MS = 10_000L
    private const val SEEK_STEP_S = 10
    private const val SEEK_DEBOUNCE_MS = 450L
    private const val HIDE_AFTER_MS = 4_000L
    private const val INFO_AFTER_MS = 5_000L
    private const val NEXT_CARD_LEAD_MS = 30_000L
    private const val NEXT_COUNTDOWN_S = 10
    private const val MIN_EPISODE_MS = 120_000L
    private const val MAX_AUTO_ADVANCES = 3
    private const val DARK_SCENE_WASH = 0.07f

    private val ACCENT = Color.rgb(22, 95, 167)
    private val ACCENT_DIM = Color.argb(200, 22, 95, 167)
    private val ACCENT_LIGHT = Color.rgb(74, 150, 226)

    private val RATES = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    private val BOOSTS = listOf(100, 125, 150, 200)
    private val BRIGHTNESS_LEVELS = listOf(100, 85, 70, 55, 40)
    private val DPAD_KEYS = setOf(
      KeyEvent.KEYCODE_DPAD_UP,
      KeyEvent.KEYCODE_DPAD_DOWN,
      KeyEvent.KEYCODE_DPAD_LEFT,
      KeyEvent.KEYCODE_DPAD_RIGHT,
      KeyEvent.KEYCODE_DPAD_CENTER,
      KeyEvent.KEYCODE_ENTER,
      KeyEvent.KEYCODE_NUMPAD_ENTER,
    )
    private val RETRYABLE = setOf(
      PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
      PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
      PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
      PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
    )
  }
}

/** Player icons drawn in code (no image resources): play, pause, ±10 s, check mark. */
private class Glyph(private val kind: Int) : Drawable() {
  private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.WHITE
    style = Paint.Style.FILL
  }
  private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.WHITE
    style = Paint.Style.STROKE
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  private val path = Path()
  private val oval = RectF()

  override fun draw(canvas: Canvas) {
    val b = bounds
    val s = minOf(b.width(), b.height()).toFloat()
    if (s <= 0f) return
    val cx = b.exactCenterX()
    val cy = b.exactCenterY()
    when (kind) {
      PLAY -> {
        path.reset()
        path.moveTo(cx - s * 0.2f, cy - s * 0.28f)
        path.lineTo(cx + s * 0.3f, cy)
        path.lineTo(cx - s * 0.2f, cy + s * 0.28f)
        path.close()
        canvas.drawPath(path, fill)
      }
      PAUSE -> {
        val w = s * 0.13f
        val h = s * 0.28f
        val gap = s * 0.08f
        canvas.drawRoundRect(cx - gap - w, cy - h, cx - gap, cy + h, w * 0.25f, w * 0.25f, fill)
        canvas.drawRoundRect(cx + gap, cy - h, cx + gap + w, cy + h, w * 0.25f, w * 0.25f, fill)
      }
      CHECK -> {
        stroke.strokeWidth = s * 0.12f
        path.reset()
        path.moveTo(cx - s * 0.32f, cy)
        path.lineTo(cx - s * 0.08f, cy + s * 0.24f)
        path.lineTo(cx + s * 0.34f, cy - s * 0.24f)
        canvas.drawPath(path, stroke)
      }
      BACK10, FORWARD10 -> {
        val r = s * 0.34f
        stroke.strokeWidth = s * 0.07f
        canvas.save()
        // The forward icon is the mirror image of the rewind one (↺ / ↻).
        if (kind == FORWARD10) canvas.scale(-1f, 1f, cx, cy)
        oval.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(oval, -90f, 270f, false, stroke)
        path.reset()
        path.moveTo(cx - s * 0.13f, cy - r)
        path.lineTo(cx + s * 0.03f, cy - r - s * 0.11f)
        path.lineTo(cx + s * 0.03f, cy - r + s * 0.11f)
        path.close()
        canvas.drawPath(path, fill)
        canvas.restore()
        fill.textSize = s * 0.26f
        fill.textAlign = Paint.Align.CENTER
        fill.typeface = Typeface.DEFAULT_BOLD
        canvas.drawText("10", cx, cy - (fill.ascent() + fill.descent()) / 2f, fill)
      }
    }
  }

  override fun setAlpha(alpha: Int) {
    fill.alpha = alpha
    stroke.alpha = alpha
    invalidateSelf()
  }

  override fun setColorFilter(colorFilter: ColorFilter?) {
    fill.colorFilter = colorFilter
    stroke.colorFilter = colorFilter
    invalidateSelf()
  }

  @Deprecated("Deprecated in Java")
  override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

  companion object {
    const val PLAY = 0
    const val PAUSE = 1
    const val BACK10 = 2
    const val FORWARD10 = 3
    const val CHECK = 4
  }
}
