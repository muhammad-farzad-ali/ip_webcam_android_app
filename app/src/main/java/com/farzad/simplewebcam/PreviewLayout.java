package com.farzad.simplewebcam;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.widget.FrameLayout;

/**
 * Centers a single child at the camera's aspect ratio inside the available space so the
 * on-screen preview is never stretched.
 */
public final class PreviewLayout extends FrameLayout {

    private float aspectRatio = 3f / 4f;

    public PreviewLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    void setAspectRatio(int contentWidth, int contentHeight) {
        if (contentWidth <= 0 || contentHeight <= 0) {
            return;
        }
        float newRatio = (float) contentWidth / (float) contentHeight;
        if (Math.abs(newRatio - aspectRatio) > 0.0001f) {
            aspectRatio = newRatio;
            requestLayout();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec));

        int availableWidth = Math.max(0, width - getPaddingLeft() - getPaddingRight());
        int availableHeight = Math.max(0, height - getPaddingTop() - getPaddingBottom());
        if (availableWidth == 0 || availableHeight == 0 || getChildCount() == 0) {
            return;
        }

        int childWidth;
        int childHeight;
        if ((float) availableWidth / (float) availableHeight > aspectRatio) {
            childHeight = availableHeight;
            childWidth = Math.round(availableHeight * aspectRatio);
        } else {
            childWidth = availableWidth;
            childHeight = Math.round(availableWidth / aspectRatio);
        }

        int childWidthSpec = MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY);
        int childHeightSpec = MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY);
        for (int i = 0; i < getChildCount(); i++) {
            getChildAt(i).measure(childWidthSpec, childHeightSpec);
        }
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        if (getChildCount() == 0) {
            return;
        }
        View child = getChildAt(0);
        int childWidth = child.getMeasuredWidth();
        int childHeight = child.getMeasuredHeight();
        int contentWidth = right - left - getPaddingLeft() - getPaddingRight();
        int contentHeight = bottom - top - getPaddingTop() - getPaddingBottom();
        int childLeft = getPaddingLeft() + (contentWidth - childWidth) / 2;
        int childTop = getPaddingTop() + (contentHeight - childHeight) / 2;
        child.layout(childLeft, childTop, childLeft + childWidth, childTop + childHeight);
    }
}
