/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.ui

import android.view.MotionEvent
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.max
import kotlin.math.min

class DragSelectTouchListener(
    private val recyclerView: RecyclerView,
    private val onRangeChanged: (start: Int, end: Int) -> Unit
) : RecyclerView.OnItemTouchListener {
    private var isActive = false
    private var anchorPosition = RecyclerView.NO_POSITION
    private var lastEndPosition = RecyclerView.NO_POSITION
    private var autoScrollDelta = 0
    private var lastX = 0f
    private var lastY = 0f

    private val autoScrollRunnable = object : Runnable {
        override fun run() {
            if (!isActive || autoScrollDelta == 0) return
            recyclerView.scrollBy(0, autoScrollDelta)
            updateSelectionAt(lastX, lastY)
            recyclerView.postOnAnimation(this)
        }
    }

    fun startDragSelection(position: Int) {
        if (position == RecyclerView.NO_POSITION) return
        isActive = true
        anchorPosition = position
        lastEndPosition = position
        recyclerView.parent?.requestDisallowInterceptTouchEvent(true)
        onRangeChanged(position, position)
    }

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        if (!isActive) return false
        if (e.actionMasked == MotionEvent.ACTION_UP ||
            e.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            stop()
            return false
        }
        return true
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        if (!isActive) return
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                lastX = e.x
                lastY = e.y
                updateSelectionAt(e.x, e.y)
                updateAutoScroll(e.y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stop()
        }
    }

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (disallowIntercept) {
            stop()
        }
    }

    private fun updateSelectionAt(x: Float, y: Float) {
        val clampedY = y.coerceIn(1f, (recyclerView.height - 1).coerceAtLeast(1).toFloat())
        val child = recyclerView.findChildViewUnder(x, clampedY) ?: return
        val pos = recyclerView.getChildAdapterPosition(child)
        if (pos == RecyclerView.NO_POSITION || pos == lastEndPosition) return
        lastEndPosition = pos
        onRangeChanged(min(anchorPosition, pos), max(anchorPosition, pos))
    }

    private fun updateAutoScroll(y: Float) {
        val hotspotPx = (56f * recyclerView.resources.displayMetrics.density).toInt()
        val maxScrollPx = (18f * recyclerView.resources.displayMetrics.density).toInt()
        val newDelta = when {
            y < hotspotPx -> -((hotspotPx - y) / hotspotPx * maxScrollPx).toInt().coerceAtLeast(4)
            y > recyclerView.height - hotspotPx ->
                ((y - (recyclerView.height - hotspotPx)) / hotspotPx * maxScrollPx)
                    .toInt().coerceAtLeast(4)
            else -> 0
        }
        if (newDelta != 0 && autoScrollDelta == 0) {
            autoScrollDelta = newDelta
            recyclerView.postOnAnimation(autoScrollRunnable)
        } else {
            autoScrollDelta = newDelta
        }
    }

    private fun stop() {
        isActive = false
        anchorPosition = RecyclerView.NO_POSITION
        lastEndPosition = RecyclerView.NO_POSITION
        autoScrollDelta = 0
        recyclerView.removeCallbacks(autoScrollRunnable)
        recyclerView.parent?.requestDisallowInterceptTouchEvent(false)
    }
}
