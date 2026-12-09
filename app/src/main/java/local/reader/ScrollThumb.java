package local.reader;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

final class ScrollThumb extends View {
    private final IntSupplier offset;
    private final IntSupplier maximum;
    private final IntConsumer seek;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final IntConsumer dragFinished;
    private final int touchSlop;
    private int startOffset;
    private float downY;
    private boolean dragging;

    ScrollThumb(Context context, IntSupplier offset, IntSupplier maximum, IntConsumer seek) {
        this(context, offset, maximum, seek, null);
    }

    ScrollThumb(Context context, IntSupplier offset, IntSupplier maximum, IntConsumer seek,
                IntConsumer dragFinished) {
        super(context);
        this.offset = offset;
        this.maximum = maximum;
        this.seek = seek;
        this.dragFinished = dragFinished;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setContentDescription("Прокрутка");
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private float trackLength() {
        return Math.max(0, getHeight() - dp(8));
    }

    private float thumbLength(int max) {
        float track = trackLength();
        return Math.min(track, Math.max(dp(84), track * getHeight() / (getHeight() + (float) max)));
    }

    private float thumbTop(int max, float length) {
        float fraction = Math.max(0, Math.min(1, offset.getAsInt() / (float) max));
        return dp(4) + (trackLength() - length) * fraction;
    }

    void update() {
        int importance = maximum.getAsInt() > 0
                ? IMPORTANT_FOR_ACCESSIBILITY_YES : IMPORTANT_FOR_ACCESSIBILITY_NO;
        if (getImportantForAccessibility() != importance) setImportantForAccessibility(importance);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        int max = maximum.getAsInt();
        if (max <= 0) return;
        float length = thumbLength(max);
        float top = thumbTop(max, length);
        float right = getWidth() - dp(4);
        paint.setColor(isPressed() ? Color.rgb(157, 143, 121) : Color.rgb(204, 190, 167));
        canvas.drawRoundRect(right - dp(8), top, right, top + length, dp(4), dp(4), paint);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int max = maximum.getAsInt();
        float length = thumbLength(max);
        float travel = trackLength() - length;
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (max <= 0 || travel <= 0) return false;
                float top = thumbTop(max, length);
                boolean onThumb = y >= top && y <= top + length;
                if (dragFinished != null) {
                    float x = event.getX();
                    if (!onThumb || x < getWidth() - dp(15) || x > getWidth() - dp(1)) return false;
                } else if (!onThumb) {
                    float fraction = (y - dp(4) - length / 2) / travel;
                    seek.accept(Math.round(Math.max(0, Math.min(1, fraction)) * max));
                }
                downY = y;
                startOffset = offset.getAsInt();
                dragging = dragFinished == null;
                getParent().requestDisallowInterceptTouchEvent(true);
                setPressed(true);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!isPressed()) return false;
                if (Math.abs(y - downY) > touchSlop) dragging = true;
                if (dragging && travel > 0) dragTo(y, travel, max);
                return true;
            case MotionEvent.ACTION_UP:
                if (!isPressed()) return false;
                if (dragFinished != null && dragging && travel > 0) dragTo(y, travel, max);
                finishDrag();
                return true;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_DOWN:
                if (isPressed()) finishDrag();
                return true;
            default:
                return isPressed();
        }
    }

    private void dragTo(float y, float travel, int max) {
        int target = Math.round(startOffset + (y - downY) / travel * max);
        seek.accept(Math.max(0, Math.min(max, target)));
    }

    private void finishDrag() {
        setPressed(false);
        getParent().requestDisallowInterceptTouchEvent(false);
        if (dragFinished != null && dragging && offset.getAsInt() != startOffset) {
            dragFinished.accept(startOffset);
        }
        dragging = false;
        invalidate();
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        int max = maximum.getAsInt();
        info.setScrollable(max > 0);
        if (max > 0) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        }
    }

    @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
        int direction = action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 1
                : action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ? -1 : 0;
        int max = maximum.getAsInt();
        if (direction == 0 || max <= 0) return super.performAccessibilityAction(action, arguments);
        int previous = offset.getAsInt();
        seek.accept(Math.max(0, Math.min(max, previous + direction * getHeight())));
        if (dragFinished != null && offset.getAsInt() != previous) dragFinished.accept(previous);
        return true;
    }
}
