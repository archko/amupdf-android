package org.vudroid.core;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;

import java.lang.ref.SoftReference;

import cn.archko.pdf.core.cache.BitmapCache;
import cn.archko.pdf.core.cache.BitmapPool;

/**
 * LOD 分块节点。
 *
 * 每个节点只负责一个 pageSliceBounds 区域的解码与绘制，层级由 Page 统一决定，
 * 节点自身不再递归分裂。这样同一时刻只存在一个 LOD 层级，避免父子节点叠加绘制。
 */
public class PageTreeNode {
    private Bitmap bitmap;
    private SoftReference<Bitmap> bitmapWeakReference;
    private String bitmapKey;
    private String decodeKey;
    private boolean decodingNow;
    private final RectF pageSliceBounds;
    final Page page;
    private final int treeNodeDepthLevel;
    final int row;
    final int col;
    private final Matrix matrix = new Matrix();
    private final Paint bitmapPaint;
    private final DocumentView documentView;
    private Rect targetRect;
    private RectF targetRectF;
    private final Rect bitmapSrcRect = new Rect();
    private ColorFilter filter;
    private int decodePriority;

    private Paint bmPaint() {
        final Paint paint = new Paint();
        paint.setColorFilter(filter);
        paint.setFilterBitmap(true);
        return paint;
    }

    PageTreeNode(DocumentView documentView, RectF pageSliceBounds, Page page,
                 int treeNodeDepthLevel, int row, int col, ColorFilter filter) {
        this.documentView = documentView;
        this.pageSliceBounds = new RectF(pageSliceBounds);
        this.page = page;
        this.treeNodeDepthLevel = treeNodeDepthLevel;
        this.row = row;
        this.col = col;
        this.filter = filter;
        bitmapPaint = bmPaint();
    }

    public void updateVisibility() {
        if (isVisible()) {
            if (getBitmap() != null) {
                restoreBitmapReference();
            } else {
                decodePageTreeNode();
            }
        } else {
            stopDecodingThisNode();
            setBitmap(null);
        }
    }

    public void invalidate() {
        release();
        stopDecodingThisNode();
    }

    void invalidateNodeBounds() {
        targetRect = null;
        targetRectF = null;
    }

    void draw(Canvas canvas) {
        if (!isVisible()) {
            return;
        }
        if (!Rect.intersects(documentView.getClipRect(), getTargetRect())) {
            return;
        }
        Bitmap bmp = getBitmap();
        if (bmp != null && !bmp.isRecycled()) {
            bitmapSrcRect.set(0, 0, bmp.getWidth(), bmp.getHeight());
            canvas.drawBitmap(bmp, bitmapSrcRect, getTargetRect(), bitmapPaint);
        }
    }

    private boolean isVisible() {
        return RectF.intersects(documentView.getViewRectForPage(), getTargetRectF());
    }

    private RectF getTargetRectF() {
        if (targetRectF == null) {
            targetRectF = new RectF(getTargetRect());
        }
        return targetRectF;
    }

    boolean hasBitmap() {
        return getLocalBitmap() != null;
    }

    public Bitmap getBitmap() {
        if (bitmap != null && !bitmap.isRecycled()) {
            return bitmap;
        }
        if (bitmapWeakReference != null) {
            Bitmap softBitmap = bitmapWeakReference.get();
            if (softBitmap != null && !softBitmap.isRecycled()) {
                bitmap = softBitmap;
                return softBitmap;
            }
        }
        String key = getCacheKey();
        Bitmap cached = BitmapCache.getInstance().getNodeBitmap(key);
        if (cached != null) {
            boolean restored = bitmap == null;
            bitmap = cached;
            bitmapKey = key;
            bitmapWeakReference = new SoftReference<>(cached);
            if (restored) {
                //命中缓存恢复引用时不会走 setBitmap,这里补一次重绘
                documentView.postInvalidateNode(getTargetRect());
                page.onTileReady();
            }
        }
        return cached;
    }

    private Bitmap getLocalBitmap() {
        if (bitmap != null && !bitmap.isRecycled()) {
            return bitmap;
        }
        if (bitmapWeakReference != null) {
            Bitmap softBitmap = bitmapWeakReference.get();
            if (softBitmap != null && !softBitmap.isRecycled()) {
                return softBitmap;
            }
        }
        return null;
    }

    void setDecodePriority(int decodePriority) {
        this.decodePriority = decodePriority;
    }

    public int getDecodePriority() {
        return decodePriority;
    }

    private String getCacheKey() {
        return "node:" + page.index + "-" + System.identityHashCode(documentView.decodeService)
                + "-gen:" + documentView.getCacheGeneration()
                + "-crop:" + page.crop
                + "-level:" + treeNodeDepthLevel
                + "-" + pageSliceBounds.left + "-" + pageSliceBounds.top
                + "-" + pageSliceBounds.right + "-" + pageSliceBounds.bottom;
    }

    private void restoreBitmapReference() {
        setBitmap(getBitmap());
    }

    private final DecodeService.DecodeCallback decodeCallback = new DecodeService.DecodeCallback() {
        @Override
        public void decodeComplete(Bitmap bitmap, boolean isThumb, Object args) {
            String resultKey = args instanceof String ? (String) args : null;
            if (bitmap == null) {
                if (resultKey == null || resultKey.equals(decodeKey)) {
                    setDecodingNow(false);
                }
                return;
            }

            //解码期间缩放档位/切边代次/节点已变化,这张图从未发布过,只能回池
            //注意要和本次请求记录的 decodeKey 比较;用当前 getCacheKey() 会漏掉已停止/回收的节点
            if (decodeKey == null || (resultKey != null && !resultKey.equals(decodeKey))) {
                BitmapPool.getInstance().release(bitmap);
                return;
            }

            setBitmap(bitmap);
            setDecodingNow(false);
            documentView.post(() -> {
                page.setAspectRatio(documentView.decodeService.getPageWidth(page.index, page.crop),
                        documentView.decodeService.getPageHeight(page.index, page.crop));
                page.onTileReady();
            });
        }

        @Override
        public boolean shouldRender(int pageNumber, boolean isFullPage) {
            Bitmap bmp = getLocalBitmap();
            if (bmp != null && !bmp.isRecycled()) {
                return false;
            }
            boolean isVisible = isVisible();
            if (!isVisible) {
                setBitmap(null);
                setDecodingNow(false);
            }
            return isVisible;
        }
    };

    public void applyFilter(ColorFilter filter) {
        this.filter = filter;
        bitmapPaint.setColorFilter(filter);
    }

    private void decodePageTreeNode() {
        if (isDecodingNow()) {
            return;
        }
        setDecodingNow(true);
        decodeKey = getCacheKey();
        documentView.decodeService.decodePage(decodeKey,
                this,
                page.crop,
                page.index,
                decodeCallback,
                page.getDecodeZoom(treeNodeDepthLevel),
                pageSliceBounds);
    }

    private void setBitmap(Bitmap newBitmap) {
        if (newBitmap == null ||
                (newBitmap.getWidth() == -1 && newBitmap.getHeight() == -1)) {
            release();
            return;
        }

        if (bitmap != newBitmap) {
            release();
            bitmap = newBitmap;
            bitmapWeakReference = new SoftReference<>(newBitmap);
            bitmapKey = getCacheKey();
            //缓存持有强引用,淘汰只删表项,绝不recycle
            BitmapCache.getInstance().addNodeBitmap(bitmapKey, newBitmap);
            documentView.postInvalidateNode(getTargetRect());
        }
    }

    /**
     * 只释放节点自身的引用,图片交给LRU缓存。离屏/回收时不要放回BitmapPool,
     * 因为缓存里可能还有别的节点/页面引用同一张图。
     */
    private void release() {
        if (bitmap != null) {
            if (!bitmap.isRecycled()) {
                String key = bitmapKey != null ? bitmapKey : getCacheKey();
                BitmapCache.getInstance().addNodeBitmap(key, bitmap);
            }
            bitmap = null;
            bitmapKey = null;
        }
        if (bitmapWeakReference != null) {
            bitmapWeakReference.clear();
            bitmapWeakReference = null;
        }
    }

    private boolean isDecodingNow() {
        return decodingNow;
    }

    private void setDecodingNow(boolean decodingNow) {
        if (this.decodingNow != decodingNow) {
            this.decodingNow = decodingNow;
            if (decodingNow) {
                documentView.progressModel.increase();
            } else {
                documentView.progressModel.decrease();
            }
        }
    }

    private Rect getTargetRect() {
        if (targetRect == null) {
            matrix.reset();
            matrix.postScale(page.bounds.width(), page.bounds.height());
            matrix.postTranslate(page.bounds.left, page.bounds.top);
            RectF rectF = new RectF();
            matrix.mapRect(rectF, pageSliceBounds);
            targetRect = new Rect((int) rectF.left, (int) rectF.top, (int) rectF.right, (int) rectF.bottom);
        }
        return targetRect;
    }

    private void stopDecodingThisNode() {
        if (!isDecodingNow()) {
            return;
        }
        if (decodeKey != null) {
            documentView.decodeService.stopDecoding(decodeKey);
            decodeKey = null;
        }
        setDecodingNow(false);
    }

    void recycle() {
        stopDecodingThisNode();
        setBitmap(null);
    }

    void discard() {
        stopDecodingThisNode();
        bitmap = null;
        bitmapKey = null;
        if (bitmapWeakReference != null) {
            bitmapWeakReference.clear();
            bitmapWeakReference = null;
        }
    }

    @Override
    public String toString() {
        return "PageTreeNode{" +
                "level=" + treeNodeDepthLevel +
                ", row=" + row +
                ", col=" + col +
                ", pageSliceBounds=" + pageSliceBounds +
                ", bitmap=" + bitmap +
                ", targetRect=" + targetRect +
                '}';
    }
}