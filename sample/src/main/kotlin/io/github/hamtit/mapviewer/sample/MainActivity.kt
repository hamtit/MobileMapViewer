package io.github.hamtit.mapviewer.sample

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import io.github.hamtit.mapviewer.LatLon
import io.github.hamtit.mapviewer.MapCircle
import io.github.hamtit.mapviewer.MapSource
import io.github.hamtit.mapviewer.MapView

// The map over the whole screen. A tap marks the place with a circle; the button tilts the map and sets it straight.
class MainActivity : Activity() {
    private lateinit var map: MapView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        MapView.installCache(applicationContext)
        map = MapView(this)
        map.moveTo(LatLon(state?.getDouble("lat") ?: 35.6812, state?.getDouble("lon") ?: 139.7671), state?.getDouble("zoom") ?: 15.0)
        if (state != null) map.turn(state.getDouble("bearing"), state.getDouble("pitch"))
        map.onTap = { map.circles = listOf(MapCircle(100.0, Color.rgb(30, 110, 230), center = it)) }
        map.load { if (!it) Toast.makeText(this, "The map could not be loaded.", Toast.LENGTH_LONG).show() }

        val tilt = Button(this).apply {
            text = "3D"
            setOnClickListener {
                val straight = map.bearing == 0.0 && map.pitch == 0.0
                map.animateTurn(0.0, if (straight) MapView.MAX_PITCH else 0.0)
            }
        }
        val credit = TextView(this).apply {
            text = MapSource.OPEN_FREE_MAP.attribution
            textSize = 10f
            setTextColor(Color.DKGRAY)
            setBackgroundColor(Color.argb(180, 255, 255, 255))
        }
        val overlay = FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(tilt, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END))
            addView(credit, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        }
        setContentView(FrameLayout(this).apply {
            addView(map)
            addView(overlay)
        })
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putDouble("lat", map.center.lat)
        state.putDouble("lon", map.center.lon)
        state.putDouble("zoom", map.zoom)
        state.putDouble("bearing", map.bearing)
        state.putDouble("pitch", map.pitch)
    }

    override fun onStart() {
        super.onStart()
        map.onResume()
    }

    override fun onStop() {
        map.onPause()
        super.onStop()
    }

    override fun onDestroy() {
        map.destroy()
        super.onDestroy()
    }
}
