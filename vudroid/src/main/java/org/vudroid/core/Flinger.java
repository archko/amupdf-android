package org.vudroid.core;

import android.os.SystemClock;

public class Flinger {

    private static final float FLING_DURATION_PARAM = 50f;
    private static final int DECELERATED_FACTOR = 3;
    private static final int DEFAULT_DURATION = 120;

    private static final int MODE_STOPPED = 0;
    private static final int MODE_SCROLL = 1;
    private static final int MODE_FLING = 2;

    private int mode = MODE_STOPPED;

    private int startX, startY;
    private int minX, minY, maxX, maxY;

    private double sinAngle;
    private double cosAngle;

    private int duration;
    private double distance;

    private int finalX, finalY;
    private int currX, currY;

    private long startTime;
    private float oldProgress;
    private int currVelocity;

    public int getCurrX() {
        return currX;
    }

    public int getCurrY() {
        return currY;
    }

    public int getFinalX() {
        return finalX;
    }

    public int getFinalY() {
        return finalY;
    }

    public int getCurrVelocity() {
        return currVelocity;
    }

    public void startScroll(
            int startX, int startY,
            int dx, int dy) {
        startScroll(startX, startY, dx, dy, DEFAULT_DURATION);
    }

    public void startScroll(
            int startX, int startY,
            int dx, int dy,
            int duration) {
        this.mode = MODE_SCROLL;

        this.startX = startX;
        this.startY = startY;

        this.currX = startX;
        this.currY = startY;

        this.finalX = startX + dx;
        this.finalY = startY + dy;

        this.duration = Math.max(1, duration);
        this.startTime = SystemClock.uptimeMillis();

        double velocityX = dx * 1000.0 / this.duration;
        double velocityY = dy * 1000.0 / this.duration;

        double velocity = Math.hypot(velocityX, velocityY);

        currVelocity = (int) Math.round(velocity);

        if (velocity > 0.0) {
            sinAngle = velocityY / velocity;
            cosAngle = velocityX / velocity;
        } else {
            sinAngle = 0;
            cosAngle = 0;
        }

        distance = Math.hypot(dx, dy);

        oldProgress = 0f;
    }

    public void fling(
            int startX, int startY,
            int velocityX, int velocityY,
            int minX, int maxX,
            int minY, int maxY) {

        this.startX = startX;
        this.startY = startY;

        this.currX = startX;
        this.currY = startY;

        this.minX = minX;
        this.maxX = maxX;
        this.minY = minY;
        this.maxY = maxY;

        double velocity = Math.hypot(
                (double) velocityX,
                (double) velocityY
        );

        if (velocity < 1.0) {
            abortAnimation();
            return;
        }

        sinAngle = velocityY / velocity;
        cosAngle = velocityX / velocity;

        initialVelocity = velocity;
        currVelocity = (int) Math.round(velocity);

        // 完全恢复原版持续时间计算，不再人为限制。
        double calculatedDuration = FLING_DURATION_PARAM * Math.sqrt(velocity);

        duration = Math.max(
                1,
                (int) Math.round(calculatedDuration)
        );

        // 完全恢复原版距离计算。
        distance = velocity * duration / DECELERATED_FACTOR / 1000.0;

        finalX = getX(1f);
        finalY = getY(1f);

        startTime = SystemClock.uptimeMillis();
        oldProgress = 0f;
        mode = MODE_FLING;
    }

    public boolean computeScrollOffset() {
        if (mode == MODE_STOPPED) {
            return false;
        }

        long elapsed = Math.max(
            0L,
            SystemClock.uptimeMillis() - startTime
        );

        // 确保最终帧一定被提交。
        if (elapsed >= duration) {
            currX = finalX;
            currY = finalY;

            oldProgress = 1f;
            currVelocity = 0;
            mode = MODE_STOPPED;

            return true;
        }

        float progress = (float) elapsed / duration;

        // 同一毫秒内重复执行，保持当前位置，不终止动画。
        if (progress <= oldProgress) {
            return true;
        }

        progress = Math.min(progress, 1f);
        oldProgress = progress;

        if (mode == MODE_FLING) {
            float f = 1f - (float) Math.pow(
                    1f - progress,
                    DECELERATED_FACTOR
            );

            currX = getX(f);
            currY = getY(f);

            currVelocity = (int) Math.round(
                    currVelocityAt(progress)
            );
        } else {
            currX = (int) Math.round(
                    startX + (finalX - startX) * progress
            );

            currY = (int) Math.round(
                    startY + (finalY - startY) * progress
            );
        }

        return true;
    }

    private double currVelocityAt(float progress) {
        // 原版三次 ease-out 曲线的速度衰减关系。
        // 使用初始速度计算，避免逐帧重复衰减。
        return initialVelocity * Math.pow(1.0 - progress, 2);
    }

    private double initialVelocity;

    public boolean isFinished() {
        // 只查询状态，不修改动画状态。
        return mode == MODE_STOPPED;
    }

    public void forceFinished() {
        mode = MODE_STOPPED;
        currVelocity = 0;
    }

    public void forceFinished(boolean force) {
        if (force) {
            abortAnimation();
        } else {
            forceFinished();
        }
    }

    public void abortAnimation() {
        mode = MODE_STOPPED;
        duration = 0;
        startTime = 0;
        oldProgress = 0f;
        currVelocity = 0;
    }

    private int getX(float f) {
        double value = startX + f * distance * cosAngle;

        if (cosAngle > 0 && startX <= maxX) {
            value = Math.min(value, maxX);
        } else if (cosAngle < 0 && startX >= minX) {
            value = Math.max(value, minX);
        }

        return (int) Math.round(value);
    }

    private int getY(float f) {
        double value = startY + f * distance * sinAngle;

        if (sinAngle > 0 && startY <= maxY) {
            value = Math.min(value, maxY);
        } else if (sinAngle < 0 && startY >= minY) {
            value = Math.max(value, minY);
        }

        return (int) Math.round(value);
    }
}
