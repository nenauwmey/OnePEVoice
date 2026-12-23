package ru.onepe.voice

import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.roundToInt

object FluidMotion {

    /**
     * Apple-design momentum projection:
     * (initialVelocity / 1000) * decelerationRate / (1 - decelerationRate)
     */
    fun project(velocityPxPerSec: Float, decelerationRate: Float = 0.996f): Float {
        return (velocityPxPerSec / 1000f) * decelerationRate / (1f - decelerationRate)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachPressSpring(
        view: View,
        pressedScale: Float = 0.95f,
        haptic: Boolean = true,
    ) {
        val springX = SpringAnimation(view, DynamicAnimation.SCALE_X, 1f).apply {
            spring = SpringForce(1f).apply {
                dampingRatio = 0.82f
                stiffness = 480f
            }
        }
        val springY = SpringAnimation(view, DynamicAnimation.SCALE_Y, 1f).apply {
            spring = SpringForce(1f).apply {
                dampingRatio = 0.82f
                stiffness = 480f
            }
        }

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (haptic) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                    springX.spring.dampingRatio = 1.0f
                    springX.spring.stiffness = 950f
                    springY.spring.dampingRatio = 1.0f
                    springY.spring.stiffness = 950f
                    springX.animateToFinalPosition(pressedScale)
                    springY.animateToFinalPosition(pressedScale)
                    false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    springX.spring.dampingRatio = 0.78f
                    springX.spring.stiffness = 420f
                    springY.spring.dampingRatio = 0.78f
                    springY.spring.stiffness = 420f
                    springX.animateToFinalPosition(1f)
                    springY.animateToFinalPosition(1f)
                    false
                }
                else -> false
            }
        }
    }

    fun materializeIn(view: View, fromOffsetY: Float = 26f, fromScale: Float = 0.94f) {
        view.alpha = 0f
        view.translationY = fromOffsetY
        view.scaleX = fromScale
        view.scaleY = fromScale

        view.animate()
            .alpha(1f)
            .setDuration(190L)
            .start()

        SpringAnimation(view, DynamicAnimation.TRANSLATION_Y, 0f).apply {
            spring = SpringForce(0f).apply {
                dampingRatio = 0.90f
                stiffness = 380f
            }
            start()
        }
        SpringAnimation(view, DynamicAnimation.SCALE_X, 1f).apply {
            spring = SpringForce(1f).apply {
                dampingRatio = 0.90f
                stiffness = 380f
            }
            start()
        }
        SpringAnimation(view, DynamicAnimation.SCALE_Y, 1f).apply {
            spring = SpringForce(1f).apply {
                dampingRatio = 0.90f
                stiffness = 380f
            }
            start()
        }
    }

    fun materializeOut(
        view: View,
        toOffsetY: Float = 18f,
        toScale: Float = 0.94f,
        onEnd: () -> Unit,
    ) {
        view.animate()
            .alpha(0f)
            .translationY(toOffsetY)
            .scaleX(toScale)
            .scaleY(toScale)
            .setDuration(140L)
            .withEndAction(onEnd)
            .start()
    }

    fun springPillScale(view: View, active: Boolean) {
        val target = if (active) 1.07f else 1.0f
        SpringAnimation(view, DynamicAnimation.SCALE_X, target).apply {
            spring = SpringForce(target).apply {
                dampingRatio = if (active) 0.72f else 0.90f
                stiffness = 460f
            }
            start()
        }
        SpringAnimation(view, DynamicAnimation.SCALE_Y, target).apply {
            spring = SpringForce(target).apply {
                dampingRatio = if (active) 0.72f else 0.90f
                stiffness = 460f
            }
            start()
        }
    }

    fun springWindowTo(
        windowManager: WindowManager,
        view: View,
        params: WindowManager.LayoutParams,
        targetX: Int,
        targetY: Int,
        velX: Float,
        velY: Float,
        onComplete: () -> Unit,
    ): Pair<SpringAnimation, SpringAnimation> {
        val holderX = FloatValueHolder(params.x.toFloat())
        val holderY = FloatValueHolder(params.y.toFloat())

        var doneX = false
        var doneY = false

        val animX = SpringAnimation(holderX).apply {
            spring = SpringForce(targetX.toFloat()).apply {
                dampingRatio = 0.80f
                stiffness = 320f
            }
            setStartVelocity(velX)
            addUpdateListener { _, value, _ ->
                params.x = value.roundToInt()
                runCatching { windowManager.updateViewLayout(view, params) }
            }
            addEndListener { _, canceled, _, _ ->
                doneX = true
                if (!canceled && doneY) onComplete()
            }
        }

        val animY = SpringAnimation(holderY).apply {
            spring = SpringForce(targetY.toFloat()).apply {
                dampingRatio = 0.80f
                stiffness = 320f
            }
            setStartVelocity(velY)
            addUpdateListener { _, value, _ ->
                params.y = value.roundToInt()
                runCatching { windowManager.updateViewLayout(view, params) }
            }
            addEndListener { _, canceled, _, _ ->
                doneY = true
                if (!canceled && doneX) onComplete()
            }
        }

        animX.start()
        animY.start()
        return animX to animY
    }
}
