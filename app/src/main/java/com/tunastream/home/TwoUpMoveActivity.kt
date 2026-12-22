package com.tunastream.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Moving and resizing one of Two at once's windows with the remote: the arrows move it, OK
 * switches between moving and resizing (the arrows then make it wider, narrower, taller or
 * shorter), and Back keeps it where it is. The window keeps its place from then on.
 */
class TwoUpMoveActivity : Activity() {
    private var which = 0
    private var resizing = false
    private lateinit var bounds: Rect
    private lateinit var screen: Rect
    private lateinit var hint: TextView
    private val worker = Executors.newSingleThreadExecutor()
    private val wanted = AtomicReference<Rect?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        which = intent.getIntExtra(EXTRA_WHICH, 0)
        screen = TwoUp.screen(this)
        bounds = Rect(TwoUp.boundsOf(this, which))
        hint = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            val pad = (resources.displayMetrics.density * 16).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
            background = GradientDrawable().apply {
                setColor(0xD0101418.toInt())
                cornerRadius = resources.displayMetrics.density * 12
            }
        }
        val root = FrameLayout(this)
        root.addView(hint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (resources.displayMetrics.density * 24).toInt() })
        setContentView(root)
        showHint()
    }

    private fun showHint() {
        val name = TwoUp.label(this, if (which == 0) TwoUp.first(this) else TwoUp.second(this))
        hint.text = getString(if (resizing) R.string.two_up_move_hint_size else R.string.two_up_move_hint_move, name)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Bigger steps when the button is held
        val step = screen.width() / (if (event.repeatCount > 2) 20 else 50)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) {
                    resizing = !resizing
                    showHint()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> change(-step, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> change(step, 0)
            KeyEvent.KEYCODE_DPAD_UP -> change(0, -step)
            KeyEvent.KEYCODE_DPAD_DOWN -> change(0, step)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    private fun change(dx: Int, dy: Int) {
        val next = Rect(bounds)
        if (resizing) {
            // Right and down make it wider and taller, left and up narrower and shorter (never under an eighth of the screen)
            next.right = (next.right + dx).coerceIn(next.left + screen.width() / 8, screen.right)
            next.bottom = (next.bottom + dy).coerceIn(next.top + screen.height() / 8, screen.bottom)
        } else {
            val x = dx.coerceIn(screen.left - next.left, screen.right - next.right)
            val y = dy.coerceIn(screen.top - next.top, screen.bottom - next.bottom)
            next.offset(x, y)
        }
        if (next == bounds) return
        bounds = next
        place(next)
    }

    /** One move at a time to the TV; each takes the newest position, so held buttons don't pile up. */
    private fun place(rect: Rect) {
        wanted.set(Rect(rect))
        worker.execute {
            val r = wanted.getAndSet(null) ?: return@execute
            TwoUp.place(applicationContext, which, r)
        }
    }

    override fun onDestroy() {
        // The apps' size follows the window's new size (once, after the last move)
        val app = applicationContext
        worker.execute { TwoUp.refit(app) }
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_WHICH = "which"

        fun open(context: Context, which: Int) {
            context.startActivity(Intent(context, TwoUpMoveActivity::class.java)
                .putExtra(EXTRA_WHICH, which).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
