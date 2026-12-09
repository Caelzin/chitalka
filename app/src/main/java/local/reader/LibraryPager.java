package local.reader;

import android.content.Context;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.ViewFlipper;
import java.util.function.IntConsumer;

final class LibraryPager extends ViewFlipper {
    private final IntConsumer select;
    private final int touchSlop;
    private final float swipeDistance;
    private float startX;
    private float startY;
    private boolean tracking;
    private boolean swipeEnabled = true;

    LibraryPager(Context context, IntConsumer select) {
        super(context);
        this.select = select;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        swipeDistance = Math.max(2 * touchSlop, 48 * getResources().getDisplayMetrics().density);
    }

    void setSwipeEnabled(boolean enabled) {
        swipeEnabled = enabled;
        if (!enabled) tracking = false;
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        if (!swipeEnabled) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startX = event.getX();
                startY = event.getY();
                tracking = true;
                break;
            case MotionEvent.ACTION_MOVE:
                if (!tracking) break;
                float horizontal = Math.abs(event.getX() - startX);
                float vertical = Math.abs(event.getY() - startY);
                if (vertical > touchSlop && vertical > horizontal) tracking = false;
                return horizontal > touchSlop && horizontal > 1.4f * vertical;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_DOWN:
                tracking = false;
                break;
            default:
                break;
        }
        return false;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!swipeEnabled) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_UP:
                float delta = event.getX() - startX;
                if (tracking && Math.abs(delta) >= swipeDistance
                        && Math.abs(delta) > 1.4f * Math.abs(event.getY() - startY)) {
                    select.accept(getDisplayedChild() + (delta < 0 ? 1 : -1));
                }
                tracking = false;
                break;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_DOWN:
                tracking = false;
                break;
            default:
                break;
        }
        return true;
    }
}
