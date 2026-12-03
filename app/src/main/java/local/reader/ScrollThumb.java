package local.reader;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

final class ScrollThumb extends View {
    private final IntSupplier offset;
    private final IntSupplier maximum;
    private final IntConsumer seek;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float dragOffset;

    ScrollThumb(Context context, IntSupplier offset, IntSupplier maximum, IntConsumer seek) {
        super(context);
        this.offset = offset;
        this.maximum = maximum;
        this.seek = seek;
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
        canvas.drawRoundRect(right - dp(12), top, right, top + length, dp(6), dp(6), paint);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int max = maximum.getAsInt();
        if (max <= 0) return false;
        float length = thumbLength(max);
        float travel = trackLength() - length;
        if (travel <= 0) return false;
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                float top = thumbTop(max, length);
                dragOffset = y >= top && y <= top + length ? y - top : length / 2;
                getParent().requestDisallowInterceptTouchEvent(true);
                setPressed(true);
                break;
            case MotionEvent.ACTION_MOVE:
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                setPressed(false);
                getParent().requestDisallowInterceptTouchEvent(false);
                invalidate();
                return true;
            default:
                return true;
        }
        float fraction = (y - dp(4) - dragOffset) / travel;
        seek.accept(Math.round(Math.max(0, Math.min(1, fraction)) * max));
        invalidate();
        return true;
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
        seek.accept(Math.max(0, Math.min(max, offset.getAsInt() + direction * getHeight())));
        return true;
    }
}
