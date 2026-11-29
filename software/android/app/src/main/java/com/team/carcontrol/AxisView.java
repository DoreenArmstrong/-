package com.team.carcontrol;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * 一维推杆控件。
 *
 * 为什么不用 SeekBar：SeekBar 有整数量化、没有"松手回中"、触摸区域也小。
 * 赛道上需要的是"推多少给多少、松手立刻归零"，所以自己画。
 *
 *   horizontal = false → 竖直推杆（油门）：上 = +1，下 = -1
 *   horizontal = true  → 水平推杆（转向）：右 = +1，左 = -1
 */
public class AxisView extends View {

    public interface Listener {
        void onValueChanged(AxisView v, float value);
    }

    private final boolean horizontal;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF track = new RectF();

    private float value = 0f;
    /** 中间死区：绝对值小于它就算 0，防止手指抖导致车走 S 形 */
    private float detent = 0.05f;
    private boolean springBack = true;
    private int accent = 0xFF3DDC84;

    private Listener listener;
    private int activePointerId = -1;
    private ValueAnimator animator;

    public AxisView(Context context, boolean horizontal) {
        super(context);
        this.horizontal = horizontal;
        setClickable(true);
    }

    public void setAccent(int color) {
        this.accent = color;
        invalidate();
    }

    public void setDetent(float d) {
        this.detent = d;
    }

    public void setSpringBack(boolean b) {
        this.springBack = b;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public float getValue() {
        return value;
    }

    /** 外部强制设值（比如急停时清零）。不会触发回弹动画。 */
    public void setValue(float v) {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        value = clamp(v);
        invalidate();
        notifyListener();
    }

    // ------------------------------------------------------------ 触摸

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                activePointerId = ev.getPointerId(0);
                if (animator != null) {
                    animator.cancel();
                    animator = null;
                }
                updateFromTouch(ev.getX(), ev.getY());
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                int idx = ev.findPointerIndex(activePointerId);
                if (idx >= 0) {
                    updateFromTouch(ev.getX(idx), ev.getY(idx));
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                activePointerId = -1;
                if (springBack) {
                    animateToZero();
                }
                return true;
            }
            default:
                return super.onTouchEvent(ev);
        }
    }

    private void updateFromTouch(float x, float y) {
        float half;
        float v;
        if (horizontal) {
            half = getWidth() / 2f - dp(26);
            if (half <= 1) {
                return;
            }
            v = (x - getWidth() / 2f) / half;
        } else {
            half = getHeight() / 2f - dp(26);
            if (half <= 1) {
                return;
            }
            v = (getHeight() / 2f - y) / half;
        }
        v = clamp(v);
        if (Math.abs(v) < detent) {
            v = 0f;
        }
        if (v != value) {
            value = v;
            invalidate();
            notifyListener();
        }
    }

    private void animateToZero() {
        if (value == 0f) {
            return;
        }
        if (animator != null) {
            animator.cancel();
        }
        animator = ValueAnimator.ofFloat(value, 0f);
        animator.setDuration(110);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            value = (float) a.getAnimatedValue();
            invalidate();
            notifyListener();
        });
        animator.start();
    }

    private void notifyListener() {
        Listener l = listener;
        if (l != null) {
            l.onValueChanged(this, value);
        }
    }

    // ------------------------------------------------------------ 绘制

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float thumbR = dp(24);
        float trackW = dp(18);

        // 轨道
        if (horizontal) {
            float pad = dp(26) + trackW / 2f;
            track.set(pad, cy - trackW / 2f, w - pad, cy + trackW / 2f);
        } else {
            float pad = dp(26) + trackW / 2f;
            track.set(cx - trackW / 2f, pad, cx + trackW / 2f, h - pad);
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFF23262D);
        canvas.drawRoundRect(track, trackW / 2f, trackW / 2f, paint);

        // 中线
        paint.setColor(0xFF3A4150);
        paint.setStrokeWidth(dp(1.5f));
        if (horizontal) {
            canvas.drawLine(cx, track.top - dp(8), cx, track.bottom + dp(8), paint);
        } else {
            canvas.drawLine(track.left - dp(8), cy, track.right + dp(8), cy, paint);
        }

        // 从中心到当前值的填充
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(accent);
        if (horizontal) {
            float x = cx + value * (w / 2f - dp(26));
            float l = Math.min(cx, x);
            float r = Math.max(cx, x);
            if (r - l > 1) {
                canvas.drawRect(l, track.top + dp(4), r, track.bottom - dp(4), paint);
            }
        } else {
            float y = cy - value * (h / 2f - dp(26));
            float t = Math.min(cy, y);
            float b = Math.max(cy, y);
            if (b - t > 1) {
                canvas.drawRect(track.left + dp(4), t, track.right - dp(4), b, paint);
            }
        }

        // 手柄
        float thumbX = horizontal ? cx + value * (w / 2f - dp(26)) : cx;
        float thumbY = horizontal ? cy : cy - value * (h / 2f - dp(26));
        paint.setColor(0xFFE6EDF3);
        canvas.drawCircle(thumbX, thumbY, thumbR, paint);
        paint.setColor(accent);
        canvas.drawCircle(thumbX, thumbY, thumbR - dp(6), paint);
    }

    // ------------------------------------------------------------ 工具

    private float clamp(float v) {
        if (v > 1f) return 1f;
        if (v < -1f) return -1f;
        return v;
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        super.onDetachedFromWindow();
    }
}
