package org.vudroid.core;

import android.graphics.*;

import java.lang.ref.SoftReference;
import java.util.Arrays;

import cn.archko.pdf.core.cache.BitmapCache;
import cn.archko.pdf.core.cache.BitmapPool;

public class PageTreeNode {
    private static int SLICE_SIZE = calculateSliceSize();

    private static int calculateSliceSize() {
        int slice = dpToPx(128);
        return slice * slice * 4;
    }

    private static int dpToPx(int dp) {
        float density = android.content.res.Resources.getSystem().getDisplayMetrics().density;
        return Math.round(dp * density);
    }
    private Bitmap bitmap;
    private SoftReference<Bitmap> bitmapWeakReference;
    private String bitmapKey;
    private String decodeKey;
    private boolean decodingNow;
    private final RectF pageSliceBounds;
    final Page page;
    private PageTreeNode[] children;
    private final int treeNodeDepthLevel;
    private Matrix matrix = new Matrix();
    private Paint bitmapPaint = null;
    private DocumentView documentView;
    private boolean invalidateFlag;
    private Rect targetRect;
    private RectF targetRectF;
    private final Paint strokePaint = strokePaint();
    private ColorFilter filter;

    private Paint bmPaint() {
        final Paint paint = new Paint();
        paint.setColorFilter(filter);
        return paint;
    }

    private Paint strokePaint() {
        final Paint strokePaint = new Paint();
        strokePaint.setColor(Color.GREEN);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(2);
        return strokePaint;
    }

    PageTreeNode(DocumentView documentView, RectF localPageSliceBounds, Page page, int treeNodeDepthLevel, PageTreeNode parent, ColorFilter filter) {
        this.documentView = documentView;
        this.pageSliceBounds = evaluatePageSliceBounds(localPageSliceBounds, parent);
        this.page = page;
        this.treeNodeDepthLevel = treeNodeDepthLevel;
        this.filter = filter;
        bitmapPaint = bmPaint();
    }

    public void updateVisibility() {
        invalidateChildren();
        if (children != null) {
            for (PageTreeNode child : children) {
                child.updateVisibility();
            }
        }
        if (isVisible()) {
            if (!thresholdHit()) {
                if (getBitmap() != null) {
                    restoreBitmapReference();
                    invalidateFlag = false;
                } else {
                    decodePageTreeNode();
                }
            }
        }
        if (!isVisibleAndNotHiddenByChildren()) {
            stopDecodingThisNode();
            setBitmap(null);
        }
    }

    public void invalidate() {
        invalidateChildren();
        invalidateRecursive();
        updateVisibility();
    }

    private void invalidateRecursive() {
        invalidateFlag = true;
        //只清节点引用,图片仍保留在LRU缓存中,避免重新解码时拿旧图挡住新任务
        release();
        if (children != null) {
            for (PageTreeNode child : children) {
                child.invalidateRecursive();
            }
        }
        stopDecodingThisNode();
    }

    void invalidateNodeBounds() {
        targetRect = null;
        targetRectF = null;
        if (children != null) {
            for (PageTreeNode child : children) {
                //System.out.println(String.format("level:%s, page:%s, slice:%s, target:%s",treeNodeDepthLevel,page.index, pageSliceBounds, getTargetRect()));
                child.invalidateNodeBounds();
            }
        }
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
            //System.out.println(String.format("level:%s, page:%s, width:%s, %s, %s",
            //        treeNodeDepthLevel, page.index, bmp.getWidth(), bmp.getHeight(), getTargetRect()));
            canvas.drawBitmap(bmp, new Rect(0, 0, bmp.getWidth(), bmp.getHeight()), getTargetRect(), bitmapPaint);
            //canvas.drawRect(getTargetRect(), strokePaint);
        }
        if (children == null) {
            return;
        }

        //System.out.println(String.format("level:%s, page:%s, %s, target:%s,%s", treeNodeDepthLevel, page.index, pageSliceBounds, getTargetRect(), documentView.getViewRect()));
        for (PageTreeNode child : children) {
            child.draw(canvas);
        }
    }

    private boolean isVisible() {
        return RectF.intersects(documentView.getViewRect(), getTargetRectF());
    }

    private RectF getTargetRectF() {
        if (targetRectF == null) {
            targetRectF = new RectF(getTargetRect());
        }
        return targetRectF;
    }

    private void invalidateChildren() {
        boolean isThresholdHit = thresholdHit();
        boolean isVisible = isVisible();
        if (isThresholdHit && children == null && isVisible) {
            final int newThreshold = treeNodeDepthLevel * 2;
            children = new PageTreeNode[]
                    {
                            new PageTreeNode(documentView, new RectF(0, 0, 0.5f, 0.5f), page, newThreshold, this, filter),
                            new PageTreeNode(documentView, new RectF(0.5f, 0, 1.0f, 0.5f), page, newThreshold, this, filter),
                            new PageTreeNode(documentView, new RectF(0, 0.5f, 0.5f, 1.0f), page, newThreshold, this, filter),
                            new PageTreeNode(documentView, new RectF(0.5f, 0.5f, 1.0f, 1.0f), page, newThreshold, this, filter)
                    };
        }
        if (!isThresholdHit && getBitmap() != null || !isVisible) {
            recycleChildren();
        }
    }

    private boolean thresholdHit() {
        if (treeNodeDepthLevel == 2) {
            return true;
        }
        float zoom = documentView.zoomModel.getZoom();
        if (documentView.getOriention() == DocumentView.VERTICAL) {
            int mainWidth = documentView.getWidth();
            float height = page.getPageHeight(mainWidth, zoom);
            return (mainWidth * zoom * height) / (treeNodeDepthLevel * treeNodeDepthLevel) > SLICE_SIZE;
        } else {
            int mainHeight = documentView.getHeight();
            float width = page.getPageWidth(mainHeight, zoom);
            return (mainHeight * zoom * width) / (treeNodeDepthLevel * treeNodeDepthLevel) > SLICE_SIZE;
        }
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
            bitmap = cached;
            bitmapKey = key;
            bitmapWeakReference = new SoftReference<>(cached);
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

    private int getZoomBucket() {
        float zoom = documentView.zoomModel.getZoom();
        if (zoom <= 0f) {
            return 0;
        }
        //按半个octave量化,避免捏合时产生大量缓存key
        return (int) Math.round(Math.log(zoom) / Math.log(2) * 2);
    }

    private String getCacheKey() {
        return String.format("node:%s-%s-gen:%s-zoom:%s-level:%s-%s-%s-%s-%s",
                page.index, System.identityHashCode(documentView.decodeService),
                documentView.getCacheGeneration(), getZoomBucket(), treeNodeDepthLevel,
                pageSliceBounds.left, pageSliceBounds.top, pageSliceBounds.right, pageSliceBounds.bottom);
    }

    private void restoreBitmapReference() {
        setBitmap(getBitmap());
    }

    private final DecodeService.DecodeCallback decodeCallback = new DecodeService.DecodeCallback() {
        @Override
        public void decodeComplete(Bitmap bitmap, boolean isThumb, Object args) {
            //if (null != bitmap) {
            //    System.out.println(String.format("DecodeService index:%s, %s-%s, bitmap:%s-%s, bounds:%s, key:%s",
            //            page.index, documentView.getWidth(), documentView.getHeight(), bitmap.getWidth(), bitmap.getHeight(),
            //            page.bounds, getCacheKey()));
            //}
            String resultKey = args instanceof String ? (String) args : null;
            if (bitmap == null) {
                if (resultKey == null || resultKey.equals(decodeKey)) {
                    setDecodingNow(false);
                }
                return;
            }

            //解码期间缩放档位/切边代次/节点已变化,这张图从未发布过,只能回池
            if (resultKey != null && !resultKey.equals(getCacheKey())) {
                BitmapPool.getInstance().release(bitmap);
                return;
            }

            setBitmap(bitmap);
            invalidateFlag = false;
            setDecodingNow(false);
            page.setAspectRatio(documentView.decodeService.getPageWidth(page.index, page.crop), documentView.decodeService.getPageHeight(page.index, page.crop));
            invalidateChildren();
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
                invalidateChildren();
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
                documentView.zoomModel.getZoom(),
                pageSliceBounds);
    }

    private RectF evaluatePageSliceBounds(RectF localPageSliceBounds, PageTreeNode parent) {
        if (parent == null) {
            return localPageSliceBounds;
        }
        final Matrix matrix = new Matrix();
        matrix.postScale(parent.pageSliceBounds.width(), parent.pageSliceBounds.height());
        matrix.postTranslate(parent.pageSliceBounds.left, parent.pageSliceBounds.top);
        final RectF sliceBounds = new RectF();
        matrix.mapRect(sliceBounds, localPageSliceBounds);
        return sliceBounds;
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
            RectF targetRectF = new RectF();
            matrix.mapRect(targetRectF, pageSliceBounds);
            targetRect = new Rect((int) targetRectF.left, (int) targetRectF.top, (int) targetRectF.right, (int) targetRectF.bottom);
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

    private boolean isHiddenByChildren() {
        if (children == null) {
            return false;
        }
        for (PageTreeNode child : children) {
            if (child.getBitmap() == null) {
                return false;
            }
        }
        return true;
    }

    void recycleChildren() {
        if (children == null) {
            return;
        }
        for (PageTreeNode child : children) {
            child.recycle();
        }
        if (!childrenContainBitmaps()) {
            children = null;
        }
    }

    private boolean containsBitmaps() {
        return getBitmap() != null || childrenContainBitmaps();
    }

    private boolean childrenContainBitmaps() {
        if (children == null) {
            return false;
        }
        for (PageTreeNode child : children) {
            if (child.containsBitmaps()) {
                return true;
            }
        }
        return false;
    }

    private void recycle() {
        stopDecodingThisNode();
        setBitmap(null);
        if (children != null) {
            for (PageTreeNode child : children) {
                child.recycle();
            }
        }
    }

    private boolean isVisibleAndNotHiddenByChildren() {
        return isVisible() && !isHiddenByChildren();
    }

    @Override
    public String toString() {
        return "PageTreeNode{" +
                "treeNodeDepthLevel=" + treeNodeDepthLevel +
                ", children=" + Arrays.toString(children) +
                ", pageSliceBounds=" + pageSliceBounds +
                ", bitmap=" + bitmap +
                ", bitmapWeakReference=" + bitmapWeakReference +
                ", targetRectF=" + targetRectF +
                ", targetRect=" + targetRect +
                ", matrix=" + matrix +
                '}';
    }
}