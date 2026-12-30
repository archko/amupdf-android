package org.vudroid.core;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;
import android.util.SparseArray;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import org.vudroid.R;
import org.vudroid.core.codec.SearchResult;
import org.vudroid.core.events.ZoomListener;
import org.vudroid.core.models.CurrentPageModel;
import org.vudroid.core.models.DecodingProgressModel;
import org.vudroid.core.models.ZoomModel;
import org.vudroid.core.multitouch.MultiTouchZoom;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import androidx.annotation.Nullable;
import cn.archko.pdf.core.cache.BitmapCache;
import cn.archko.pdf.core.common.AnnotationManager;
import cn.archko.pdf.core.entity.APage;
import cn.archko.pdf.core.entity.AnnotationPath;
import cn.archko.pdf.core.entity.DrawType;
import cn.archko.pdf.core.entity.Offset;
import cn.archko.pdf.core.entity.PathConfig;
import cn.archko.pdf.core.link.Hyperlink;
import cn.archko.pdf.core.utils.ColorUtil;

public class DocumentView extends View implements ZoomListener {

    public static final String TAG = "DocumentView";
    final ZoomModel zoomModel;
    private final CurrentPageModel currentPageModel;
    DecodeService decodeService;
    private final SparseArray<Page> pages = new SparseArray<>();
    private final List<Page> lastPages = new ArrayList<>();
    private boolean isInitialized = false;
    private int pageToGoTo = -1;
    private float reloadProgress = -1f;
    private int xToScroll;
    private int yToScroll;
    private final Flinger scroller;
    DecodingProgressModel progressModel;
    private final RectF viewRect = new RectF();
    private boolean viewRectValid;
    private RectF viewRectForPage;
    private boolean inZoom;
    private MultiTouchZoom multiTouchZoom;
    public static final int HORIZONTAL = LinearLayout.HORIZONTAL;
    public static final int VERTICAL = LinearLayout.VERTICAL;
    private int oriention = VERTICAL;
    private boolean twoColumn = false;
    private float twoColumnRowHeight = 0f;
    private ColorFilter filter;

    private static final AtomicInteger CACHE_GENERATION = new AtomicInteger();
    private int cacheGeneration = CACHE_GENERATION.incrementAndGet();
    private final Rect clipRect = new Rect();
    private boolean invalidateScheduled;
    private boolean fullInvalidatePending;
    private boolean hasPendingInvalidateRect;
    private final Rect pendingInvalidateRect = new Rect();

    AnnotationManager annotationManager = null;
    private boolean selection;
    private boolean draw;

    // 选择模式相关状态
    private static final int SELECTION_DRAG_NONE = 0;
    private static final int SELECTION_DRAG_NEW = 1;
    private static final int SELECTION_DRAG_START = 2;
    private static final int SELECTION_DRAG_END = 3;
    private static final float SELECTION_HANDLE_ANGLE = 28f;

    private boolean isSelecting = false;
    private int selectionDragMode = SELECTION_DRAG_NONE;
    private Page selectedPage = null;
    // 选择区间的两个锚点，页面原始坐标
    private float pageSelectionStartX, pageSelectionStartY;
    private float pageSelectionEndX, pageSelectionEndY;
    private final List<RectF> activePageSelectionRects = new ArrayList<>();
    private final List<RectF> activeSelectionRects = new ArrayList<>();
    private final PointF selectionStartHandleTip = new PointF();
    private final PointF selectionEndHandleTip = new PointF();
    private boolean hasSelectionHandles = false;
    private String currentSelectedText = "";

    private Path selectionHandlePath;
    private Paint selectionHandlePaint;
    private Paint selectionHandleStrokePaint;
    private float selectionHandleRadius;

    private PopupWindow selectionPopup;

    // 缩放结束后忽略紧接着的一次单击,避免松手被当成点击而跳页
    private boolean ignoreNextTap = false;

    // 绘制模式相关状态
    private boolean isDrawing = false;
    private Page drawingPage = null;
    private final List<PointF> drawingPoints = new ArrayList<>();
    private Paint drawingPaint;
    private final Path drawPath = new Path();
    private final PointF drawPoint = new PointF();
    private final PointF drawPoint2 = new PointF();
    private PathConfig pathConfig = new PathConfig();

    private final GestureDetector mGestureDetector;
    boolean crop = false;
    private DocViewListener docViewListener;
    private int speakingPage = -1;

    float widthAccum = 0;

    float heightAccum = 0;

    public int getOriention() {
        return oriention;
    }

    int getCacheGeneration() {
        return cacheGeneration;
    }

    private void invalidateCacheGeneration() {
        cacheGeneration = CACHE_GENERATION.incrementAndGet();
        BitmapCache.getInstance().clearNode();
    }

    public void setOriention(int oriention) {
        if (this.oriention != oriention) {
            clearSelectionState();
            if (isInitialized && pageToGoTo < 0) {
                //切换方向时保留当前页与页内偏移
                pageToGoTo = getCurrentPage();
                xToScroll = getCurrentPageOffsetX();
                yToScroll = getCurrentPageOffsetY();
            } else if (pageToGoTo < 0) {
                pageToGoTo = getCurrentPage();
            }
            this.oriention = oriention;
            zoomModel.setZoom(1f);
            invalidateCacheGeneration();
            if (null != decodeService) {
                decodeService.setOriention(oriention);
            }

            Log.d(TAG, String.format("setOriention:%s, page:%s", oriention, pageToGoTo));

            requestLayout();
        }
    }

    public boolean isTwoColumn() {
        return twoColumn;
    }

    public void setTwoColumn(boolean twoColumn) {
        if (this.twoColumn == twoColumn) {
            return;
        }
        clearSelectionState();
        if (isInitialized && pageToGoTo < 0) {
            //切换列数时保留当前页
            pageToGoTo = getCurrentPage();
            xToScroll = 0;
            yToScroll = 0;
        }
        this.twoColumn = twoColumn;
        viewRectValid = false;
        viewRectForPage = null;
        requestLayout();
        invalidate();
    }

    public void setCrop(boolean crop) {
        if (this.crop != crop) {
            clearSelectionState();
            this.crop = crop;
            invalidateCacheGeneration();
            isInitialized = false;
            pageToGoTo = getCurrentPage();
            init();
            updatePageVisibility();
        }
    }

    public void setSelection(boolean selection) {
        if (this.selection != selection) {
            this.selection = selection;
            if (selection) {
                this.draw = false;
            }
            resetGestureState();
            invalidate();
            Log.d(TAG, "设置选择模式: " + selection);
        }
    }

    public void setDraw(boolean draw) {
        if (this.draw != draw) {
            this.draw = draw;
            if (draw) {
                this.selection = false;
            }
            resetGestureState();
            initDrawingPaint();
            invalidate();
            Log.d(TAG, "设置绘制模式: " + draw);
        }
    }

    public void setDrawConfig(PathConfig pathConfig) {
        this.pathConfig = pathConfig;
        initDrawingPaint();
        Log.d(TAG, String.format("设置绘制配置: cofig:%s", pathConfig));
    }

    public void setAnnotationManager(AnnotationManager annotationManager) {
        this.annotationManager = annotationManager;
    }

    private void resetGestureState() {
        if (pages != null) {
            for (int i = 0; i < pages.size(); i++) {
                Page page = pages.valueAt(i);
                if (page != null) {
                    page.clearTextSelection();
                }
            }
        }

        clearSelectionState();
        isDrawing = false;
        drawingPage = null;
        drawingPoints.clear();
    }

    private void clearSelectionState() {
        dismissSelectionToolbar();
        if (selectedPage != null) {
            selectedPage.clearTextSelection();
        }
        selectedPage = null;
        activePageSelectionRects.clear();
        activeSelectionRects.clear();
        selectionStartHandleTip.set(0f, 0f);
        selectionEndHandleTip.set(0f, 0f);
        hasSelectionHandles = false;
        currentSelectedText = "";
        isSelecting = false;
        selectionDragMode = SELECTION_DRAG_NONE;
    }

    private void clearSelection() {
        clearSelectionState();
        invalidate();
    }

    private void initDrawingPaint() {
        drawingPaint = new Paint();
        drawingPaint.setColor(pathConfig.getColor());
        drawingPaint.setStrokeWidth(pathConfig.getStrokeWidth());
        drawingPaint.setStyle(Paint.Style.STROKE);
        drawingPaint.setAntiAlias(true);
        drawingPaint.setStrokeCap(Paint.Cap.ROUND);
        drawingPaint.setStrokeJoin(Paint.Join.ROUND);
    }

    public DocumentView(Context context, final ZoomModel zoomModel,
                        int oriention, int scrollX, int scrollY,
                        DecodingProgressModel progressModel,
                        CurrentPageModel currentPageModel,
                        DocViewListener docViewListener) {
        super(context);
        this.zoomModel = zoomModel;
        this.oriention = oriention;
        this.xToScroll = scrollX;
        this.yToScroll = scrollY;
        this.progressModel = progressModel;
        this.currentPageModel = currentPageModel;
        setKeepScreenOn(true);
        scroller = new Flinger();
        setFocusable(true);
        setFocusableInTouchMode(true);
        initMultiTouchZoomIfAvailable(zoomModel);
        mGestureDetector = new GestureDetector(context, new MySimpleOnGestureListener());
        this.docViewListener = docViewListener;
    }

    private void initMultiTouchZoomIfAvailable(ZoomModel zoomModel) {
        try {
            multiTouchZoom = (MultiTouchZoom) Class.forName("org.vudroid.core.multitouch.MultiTouchZoomImpl").getConstructor(ZoomModel.class).newInstance(zoomModel);
        } catch (Exception e) {
            Log.d(TAG, "Multi touch zoom is not available: " + e);
        }
    }

    public void setDecodeService(DecodeService decodeService) {
        this.decodeService = decodeService;
        decodeService.setOriention(oriention);
    }

    private void init() {
        if (isInitialized || decodeService.getPageCount() < 1) {
            return;
        }

        for (int i = 0; i < decodeService.getPageCount(); i++) {
            final int width = decodeService.getEffectivePagesWidth(i, crop);
            final int height = decodeService.getEffectivePagesHeight(i, crop);
            Page page = new Page(this, i, crop, filter);
            pages.put(i, page);
            page.setAspectRatio(width, height);
        }
        Log.d(TAG, String.format("DecodeService:%s, pageToGoTo:%s, w-h:%s-%s", pages.size(), pageToGoTo, getWidth(), getHeight()));
        isInitialized = true;
        currentPageModel.setPageCount(decodeService.getPageCount());
        invalidatePageSizes();
        goToPageImpl(pageToGoTo);
    }

    private void goToPageImpl(final int toPage) {
        Page page = pages.get(toPage);
        if (null == page) {
            Log.d(TAG, String.format("goToPageImpl.error:%s-%s", toPage, pages.size()));
            return;
        }

        //先定位到页面,再在页面范围内应用页面内偏移.
        int pageWidth = Math.max(0, page.getRight() - page.getLeft());
        int pageHeight = Math.max(0, page.getBottom() - page.getTop());
        int offsetX = Math.max(0, Math.min(xToScroll, Math.max(0, pageWidth - 1)));
        int offsetY = Math.max(0, Math.min(yToScroll, Math.max(0, pageHeight - 1)));
        int scrollX = page.getLeft() + offsetX;
        int scrollY = page.getTop() + offsetY;

        Log.d(TAG, String.format("goToPageImpl.pageOffsetX:%s, pageOffsetY:%s, scrollX:%s, scrollY:%s, page:%s",
                                 xToScroll, yToScroll, scrollX, scrollY, page));
        xToScroll = 0;
        yToScroll = 0;

        scrollTo(scrollX, scrollY);
        pageToGoTo = -1;
    }

    private boolean viewportUpdatePosted;

    private int lastNotifiedPage = -1;
    private final List<Page> visiblePagesScratch = new ArrayList<>();

    private final Runnable viewportUpdateRunnable = () -> {
        viewportUpdatePosted = false;
        updateCurrentPageNotification();
        updatePageVisibility();
    };

    private void updateCurrentPageNotification() {
        int page = getCurrentPage();
        if (page != lastNotifiedPage) {
            lastNotifiedPage = page;
            if (docViewListener != null) {
                docViewListener.setCurrentPage(page);
            }
        }
    }

    private void scheduleViewportUpdate() {
        if (!viewportUpdatePosted) {
            viewportUpdatePosted = true;
            postOnAnimation(viewportUpdateRunnable);
        }
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);

        if (inZoom) {
            return;
        }

        scheduleViewportUpdate();
    }

    private int findRowForY(float y) {
        if (twoColumnRowHeight <= 0f || pages.size() == 0) {
            return 0;
        }
        int rowCount = (pages.size() + 1) / 2;
        int row = (int) Math.floor(y / twoColumnRowHeight);
        if (row < 0) {
            row = 0;
        }
        if (row >= rowCount) {
            row = rowCount - 1;
        }
        return row;
    }

    private void updatePageVisibility() {
        //onLayout/scroll 的 post 可能早于 init 执行，pages 为空时直接返回
        if (!isInitialized || pages.size() == 0) {
            return;
        }

        List<Page> visibleList = visiblePagesScratch;
        visibleList.clear();

        int currentPage = binarySearchCurrentPage();
        if (currentPage == -1) {
            currentPage = 0;
        }

        if (oriention == VERTICAL && twoColumn && twoColumnRowHeight > 0f) {
            RectF pageViewRect = getViewRect();
            int firstRow = findRowForY(pageViewRect.top);
            int lastRow = findRowForY(pageViewRect.bottom - 1f);
            for (int row = firstRow; row <= lastRow; row++) {
                int leftIndex = row * 2;
                Page leftPage = pages.get(leftIndex);
                if (leftPage != null && leftPage.isVisible()) {
                    visibleList.add(leftPage);
                }
                int rightIndex = leftIndex + 1;
                Page rightPage = pages.get(rightIndex);
                if (rightPage != null && rightPage.isVisible()) {
                    visibleList.add(rightPage);
                }
            }
        } else {
            // 只收集可见页面
            for (int i = currentPage; i >= 0; i--) {
                Page page = pages.valueAt(i);
                if (page.isVisible()) {
                    visibleList.add(0, page);
                } else {
                    break;
                }
            }

            for (int i = currentPage + 1; i < pages.size(); i++) {
                Page page = pages.valueAt(i);
                if (page.isVisible()) {
                    visibleList.add(page);
                } else {
                    break;
                }
            }
        }

        // 可见页在滚动时需要持续更新 tile 窗口
        for (Page page : visibleList) {
            page.updateVisibility();
        }

        // 预加载相邻页缩略图,翻页时先显示完整底图,避免逐块变清晰
        preloadThumbnails(currentPage);

        // 更新离开可见范围的页面
        for (Page page : lastPages) {
            if (!visibleList.contains(page)) {
                page.updateVisibility();
            }
        }

        lastPages.clear();
        lastPages.addAll(visibleList);
    }

    private static final float PRELOAD_SCREENS = 0.6f;

    private void preloadThumbnails(int currentPage) {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0 || pages.size() == 0) {
            return;
        }
        float left = getScrollX();
        float top = getScrollY();
        float right = left + width;
        float bottom = top + height;
        if (oriention == HORIZONTAL) {
            left -= width * PRELOAD_SCREENS;
            right += width * PRELOAD_SCREENS;
        } else {
            top -= height * PRELOAD_SCREENS;
            bottom += height * PRELOAD_SCREENS;
        }

        for (int i = currentPage; i >= 0; i--) {
            Page page = pages.get(i);
            if (page == null || page.bounds == null) {
                continue;
            }
            if (oriention == HORIZONTAL) {
                if (page.bounds.right < left) {
                    break;
                }
            } else if (page.bounds.bottom < top) {
                break;
            }
            if (page.bounds.right > left && page.bounds.left < right
                && page.bounds.bottom > top && page.bounds.top < bottom) {
                page.preloadThumb();
            }
        }
        for (int i = currentPage + 1; i < pages.size(); i++) {
            Page page = pages.get(i);
            if (page == null || page.bounds == null) {
                continue;
            }
            if (oriention == HORIZONTAL) {
                if (page.bounds.left > right) {
                    break;
                }
            } else if (page.bounds.top > bottom) {
                break;
            }
            if (page.bounds.right > left && page.bounds.left < right
                && page.bounds.bottom > top && page.bounds.top < bottom) {
                page.preloadThumb();
            }
        }
    }

    public void commitZoom() {
        inZoom = false;
        if (!isInitialized) {
            return;
        }
        updatePageVisibility();
    }

    public void showDocument(boolean crop) {
        this.crop = crop;
        invalidateCacheGeneration();
        // use post to ensure that document view has width and height before decoding begin
        post(() -> {
            init();
            updatePageVisibility();
        });
    }

    public float getReadingProgress() {
        if (!isInitialized || pages.size() == 0) {
            return 0f;
        }
        if (oriention == HORIZONTAL) {
            if (widthAccum <= 0f) {
                return 0f;
            }
            return Math.max(0f, Math.min(1f, getScrollX() / widthAccum));
        }
        if (heightAccum <= 0f) {
            return 0f;
        }
        return Math.max(0f, Math.min(1f, getScrollY() / heightAccum));
    }

    public void reloadPages(float progress) {
        stopScroller();
        for (int i = 0; i < pages.size(); i++) {
            Page page = pages.valueAt(i);
            if (page != null) {
                page.recycle();
            }
        }
        pages.clear();
        lastPages.clear();
        xToScroll = 0;
        yToScroll = 0;
        pageToGoTo = 0;
        isInitialized = false;
        reloadProgress = progress;
        cacheGeneration = CACHE_GENERATION.incrementAndGet();
        BitmapCache.getInstance().clear();
        post(() -> {
            init();
            if (isInitialized && reloadProgress >= 0f) {
                goToProgress(reloadProgress);
                reloadProgress = -1f;
            }
            updatePageVisibility();
            invalidate();
        });
    }

    private void goToProgress(float progress) {
        if (pages.size() == 0) {
            return;
        }
        float value = Math.max(0f, Math.min(1f, progress));
        if (oriention == HORIZONTAL) {
            int targetX = (int) (value * widthAccum);
            for (int i = 0; i < pages.size(); i++) {
                Page page = pages.valueAt(i);
                if (page.bounds.right > targetX || i == pages.size() - 1) {
                    goToPageImpl(i);
                    scrollTo(targetX, getScrollY());
                    return;
                }
            }
        } else {
            int targetY = (int) (value * heightAccum);
            for (int i = 0; i < pages.size(); i++) {
                Page page = pages.valueAt(i);
                if (page.bounds.bottom > targetY || i == pages.size() - 1) {
                    goToPageImpl(i);
                    scrollTo(getScrollX(), targetY);
                    return;
                }
            }
        }
    }

    public void goToPage(int toPage) {
        xToScroll = 0;
        yToScroll = 0;
        if (isInitialized) {
            goToPageImpl(toPage);
        } else {
            pageToGoTo = toPage;
        }
    }

    /**
     * 先定位到页面,再应用相对于页面左上角的页内偏移.
     */
    public void goToPage(int toPage, int pageOffsetX, int pageOffsetY) {
        xToScroll = pageOffsetX;
        yToScroll = pageOffsetY;
        if (isInitialized) {
            goToPageImpl(toPage);
        } else {
            pageToGoTo = toPage;
        }
    }

    public int getCurrentPageOffsetX() {
        Page page = pages.get(getCurrentPage());
        if (page == null || page.bounds == null) {
            return 0;
        }
        return Math.max(0, Math.round(getScrollX() - page.bounds.left));
    }

    public int getCurrentPageOffsetY() {
        Page page = pages.get(getCurrentPage());
        if (page == null || page.bounds == null) {
            return 0;
        }
        return Math.max(0, Math.round(getScrollY() - page.bounds.top));
    }

    public int getCurrentPage() {
        Page page;
        int current = binarySearchCurrentPage();
        //Log.d(TAG, String.format("getCurrentPage.current:%s, scrollY:%s", current, getScrollY()));
        if (current == -1) {
            for (int i = 0; i < pages.size(); i++) {
                page = pages.valueAt(i);
                if (page.isVisible()) {
                    return pages.keyAt(i);
                }
            }
        } else {
            for (int i = current; i >= 0; i--) {
                page = pages.valueAt(i);
                if (page.isVisible()) {
                    return pages.keyAt(i);
                }
            }

            if (current < pages.size() - 2) {
                for (int i = current + 1; i < pages.size(); i++) {
                    page = pages.valueAt(i);
                    if (page.isVisible()) {
                        return pages.keyAt(i);
                    }
                }
            }
        }
        return 0;
    }

    public int binarySearchCurrentPage() {
        int low = 0;
        int high = pages.size() - 1;
        int middle = 0;

        if (low > high) {
            return -1;
        }

        Page page = null;
        int scrollX = getScrollX();
        int scrollY = getScrollY();
        if (oriention == VERTICAL) {
            if (twoColumn && twoColumnRowHeight > 0f) {
                int rowCount = (pages.size() + 1) / 2;
                int rowLow = 0;
                int rowHigh = rowCount - 1;
                while (rowLow <= rowHigh) {
                    int row = (rowLow + rowHigh) / 2;
                    float rowTop = row * twoColumnRowHeight;
                    float rowBottom = rowTop + twoColumnRowHeight;
                    if (rowBottom <= scrollY) {
                        rowLow = row + 1;
                    } else if (rowTop > scrollY) {
                        rowHigh = row - 1;
                    } else {
                        int leftIndex = row * 2;
                        int rightIndex = leftIndex + 1;
                        Page leftPage = pages.get(leftIndex);
                        Page rightPage = pages.get(rightIndex);
                        if (leftPage != null && rightPage != null) {
                            float viewCenterX = scrollX + getWidth() / 2f;
                            float leftDistance = Math.abs(viewCenterX - leftPage.bounds.centerX());
                            float rightDistance = Math.abs(viewCenterX - rightPage.bounds.centerX());
                            if (rightDistance < leftDistance) {
                                return rightIndex;
                            }
                        }
                        return leftIndex;
                    }
                }
                return -1;
            }
            while (low <= high) {
                middle = (low + high) / 2;
                page = pages.valueAt(middle);
                if (page.bounds.bottom <= scrollY) {
                    low = middle + 1;
                } else if (page.bounds.top > scrollY) {
                    high = middle - 1;
                } else {
                    return middle;
                }
            }
        } else {
            while (low <= high) {
                middle = (low + high) / 2;
                page = pages.valueAt(middle);
                if (page.bounds.right <= scrollX) {
                    low = middle + 1;
                } else if (page.bounds.left > scrollX) {
                    high = middle - 1;
                } else {
                    return middle;
                }
            }
        }

        return -1;
    }

    public Page getEventPage(MotionEvent e) {
        if (decodeService.getPageCount() < 1) {
            return null;
        }

        Page page = null;

        float evtX = e.getX();
        float evtY = e.getY();

        int scrollX = getScrollX();
        int scrollY = getScrollY();

        int current = binarySearchCurrentPage();
        if (current == -1) {
            for (int i = 0; i < pages.size(); i++) {
                page = pages.valueAt(i);
                if (page.isVisible()) {
                    if (oriention == VERTICAL) {
                        if ((page.bounds.top - scrollY) < evtY && (page.bounds.bottom - scrollY) > evtY
                            && (page.bounds.left - scrollX) < evtX && (page.bounds.right - scrollX) > evtX) {
                            return page;
                        }
                    } else {
                        if ((page.bounds.left - scrollX) < evtX && (page.bounds.right - scrollX) > evtX) {
                            return page;
                        }
                    }
                }
            }
        } else {
            for (int i = current; i >= 0; i--) {
                page = pages.valueAt(i);
                if (page.isVisible()) {
                    if (oriention == VERTICAL) {
                        if ((page.bounds.top - scrollY) < evtY && (page.bounds.bottom - scrollY) > evtY
                            && (page.bounds.left - scrollX) < evtX && (page.bounds.right - scrollX) > evtX) {
                            return page;
                        }
                    } else {
                        if ((page.bounds.left - scrollX) < evtX && (page.bounds.right - scrollX) > evtX) {
                            return page;
                        }
                    }
                }
            }

            for (int i = current; i < pages.size(); i++) {
                page = pages.valueAt(i);
                if (page.isVisible()) {
                    if (oriention == VERTICAL) {
                        if ((page.bounds.top - scrollY) < evtY && (page.bounds.bottom - scrollY) > evtY
                            && (page.bounds.left - scrollX) < evtX && (page.bounds.right - scrollX) > evtX) {
                            return page;
                        }
                    } else {
                        if ((page.bounds.left - scrollX) < evtX && (page.bounds.right - scrollX) > evtX) {
                            return page;
                        }
                    }
                }
            }
        }

        return page;
    }

    public void zoomChanged(float newZoom, float oldZoom) {
        inZoom = true;
        stopScroller();
        if (!isInitialized) {
            return;
        }
        clearSelectionState();
        final float ratio = newZoom / oldZoom;
        invalidatePageSizes();
        scrollTo((int) ((getScrollX() + getWidth() / 2f) * ratio - getWidth() / 2f), (int) ((getScrollY() + getHeight() / 2f) * ratio - getHeight() / 2f));
        postInvalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        super.onTouchEvent(ev);

        if (!isInitialized) {
            return true;
        }

        // 根据当前模式处理触摸事件
        if (selection) {
            return handleSelectionTouch(ev);
        } else if (draw) {
            return handleDrawTouch(ev);
        } else {
            // 普通视图模式
            return handleViewModeTouch(ev);
        }
    }

    private boolean handleViewModeTouch(MotionEvent ev) {
        if (multiTouchZoom != null) {
            if (multiTouchZoom.onTouchEvent(ev)) {
                return true;
            }

            if (multiTouchZoom.isResetLastPointAfterZoom()) {
                multiTouchZoom.setResetLastPointAfterZoom(false);
                // 缩放期间手势检测器没有收到事件,内部保存的还是缩放前的触点和待触发的单击,
                // 直接继续处理会按旧触点算出一大段位移,或者把松手当成点击导致跳页。
                // 先取消残留手势,再用当前触点重新起始一次,后续移动才以当前位置为基准。
                MotionEvent cancel = MotionEvent.obtain(ev);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                mGestureDetector.onTouchEvent(cancel);
                cancel.recycle();

                if (ev.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    MotionEvent down = MotionEvent.obtain(ev);
                    down.setAction(MotionEvent.ACTION_DOWN);
                    mGestureDetector.onTouchEvent(down);
                    down.recycle();
                    ignoreNextTap = true;
                }
                return true;
            }
        }

        if (mGestureDetector.onTouchEvent(ev)) {
            return true;
        }

        return true;
    }

    private boolean handleSelectionTouch(MotionEvent ev) {
        int action = ev.getActionMasked();
        float x = ev.getX();
        float y = ev.getY();

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                return handleSelectionDown(x, y);
            case MotionEvent.ACTION_MOVE:
                return handleSelectionMove(x, y);
            case MotionEvent.ACTION_UP:
                return handleSelectionUp(false);
            case MotionEvent.ACTION_CANCEL:
                return handleSelectionUp(true);
        }
        return true;
    }

    private boolean handleDrawTouch(MotionEvent ev) {
        int action = ev.getAction();
        float x = ev.getX();
        float y = ev.getY();

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                return handleDrawDown(x, y);
            case MotionEvent.ACTION_MOVE:
                return handleDrawMove(x, y);
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                return handleDrawUp();
        }
        return true;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    lineByLineMoveTo(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    lineByLineMoveTo(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    verticalDpadScroll(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    verticalDpadScroll(-1);
                    return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void verticalDpadScroll(int direction) {
        mCurrentFlingRunnable = new FlingRunnable();
        mCurrentFlingRunnable.startScroll(getScrollX(), getScrollY(), 0, direction * getHeight() / 2);
        post(mCurrentFlingRunnable);
    }

    private void lineByLineMoveTo(int direction) {
        mCurrentFlingRunnable = new FlingRunnable();
        if (direction == 1 ? getScrollX() == getRightLimit() : getScrollX() == getLeftLimit()) {
            mCurrentFlingRunnable.startScroll(getScrollX(), getScrollY(), direction * (getLeftLimit() - getRightLimit()), (int) (direction * pages.get(getCurrentPage()).bounds.height() / 50));
        } else {
            mCurrentFlingRunnable.startScroll(getScrollX(), getScrollY(), direction * getWidth() / 2, 0);
        }
        post(mCurrentFlingRunnable);
    }

    private int getTopLimit() {
        return 0;
    }

    private int getLeftLimit() {
        return 0;
    }

    private int getBottomLimit() {
        if (pages.size() == 0) {
            return 0;
        }
        if (oriention == HORIZONTAL) {
            return Math.max(0, (int) (getHeight() * zoomModel.getZoom()) - getHeight());
        } else {
            return Math.max(0, (int) Math.ceil(heightAccum) - getHeight());
        }
    }

    private int getRightLimit() {
        if (pages.size() == 0) {
            return 0;
        }
        if (oriention == HORIZONTAL) {
            return Math.max(0, (int) pages.get(pages.size() - 1).bounds.right - getWidth());
        } else {
            float contentWidth;
            if (twoColumn) {
                float cellWidth = getWidth() / 2f * zoomModel.getZoom();
                contentWidth = Math.min(2, pages.size()) * cellWidth;
            } else {
                contentWidth = getWidth() * zoomModel.getZoom();
            }
            return Math.max(0, (int) contentWidth - getWidth());
        }
    }

    @Override
    public void scrollTo(int x, int y) {
        int oldScrollX = getScrollX();
        int oldScrollY = getScrollY();
        try {
            super.scrollTo(Math.min(Math.max(x, getLeftLimit()), getRightLimit()), Math.min(Math.max(y, getTopLimit()), getBottomLimit()));
        } catch (Exception ignored) {

        }
        if (oldScrollX != getScrollX() || oldScrollY != getScrollY()) {
            dismissSelectionToolbar();
        }
        viewRectValid = false;
        viewRectForPage = null;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        clearSelectionState();
        viewRectValid = false;
        viewRectForPage = null;
    }

    @Override
    protected void onDetachedFromWindow() {
        dismissSelectionToolbar();
        super.onDetachedFromWindow();
    }

    RectF getViewRect() {
        if (!viewRectValid) {
            viewRect.set(getScrollX(), getScrollY(), getScrollX() + getWidth(), getScrollY() + getHeight());
            viewRectValid = true;
        }
        return viewRect;
    }

    Rect getClipRect() {
        return clipRect;
    }

    /**
     * 解码完成/缓存命中后请求重绘。
     *
     * 传入的是文档内容坐标，只重绘落在当前可见区域内的脏区域；
     * 不可见区域的 tile 完成时不触发重绘，多个 tile 的脏矩形在 UI 线程合并。
     */
    void postInvalidateNode(Rect docRect) {
        //解码线程也会调用,这里只做脏矩形合并,不访问 View 的 scroll 状态。
        synchronized (this) {
            if (docRect == null) {
                fullInvalidatePending = true;
            } else if (!fullInvalidatePending) {
                if (!hasPendingInvalidateRect) {
                    pendingInvalidateRect.set(docRect);
                    hasPendingInvalidateRect = true;
                } else {
                    pendingInvalidateRect.union(docRect);
                }
            }
            if (invalidateScheduled) {
                return;
            }
            invalidateScheduled = true;
        }
        post(invalidateRunnable);
    }

    void postInvalidateNode(RectF docRect) {
        if (docRect == null) {
            postInvalidateNode((Rect) null);
        } else {
            postInvalidateNode(new Rect((int) docRect.left, (int) docRect.top,
                    (int) Math.ceil(docRect.right), (int) Math.ceil(docRect.bottom)));
        }
    }

    private final Runnable invalidateRunnable = new Runnable() {
        @Override
        public void run() {
            boolean full;
            boolean hasRect = false;
            final Rect dirty = new Rect();
            synchronized (DocumentView.this) {
                invalidateScheduled = false;
                full = fullInvalidatePending;
                fullInvalidatePending = false;
                if (hasPendingInvalidateRect) {
                    dirty.set(pendingInvalidateRect);
                    pendingInvalidateRect.setEmpty();
                    hasPendingInvalidateRect = false;
                    hasRect = true;
                }
            }
            if (full) {
                postInvalidateOnAnimation();
                return;
            }
            if (!hasRect) {
                return;
            }
            // 不要在这里手动减去 scroll：postInvalidateOnAnimation(l,t,r,b)
            // 接收的是内容坐标，框架内部还会再减去一次 scroll。重复减会导致
            // 滚动后脏矩形被平移到屏幕外，tile 解码完成后不重绘，看起来像
            // 有些 tile 一直停留在缩略图，滑动一下才刷新。
            int width = getWidth();
            int height = getHeight();
            if (width <= 0 || height <= 0) {
                return;
            }
            int scrollX = getScrollX();
            int scrollY = getScrollY();
            int viewRight = scrollX + width;
            int viewBottom = scrollY + height;
            if (dirty.right <= scrollX || dirty.left >= viewRight
                || dirty.bottom <= scrollY || dirty.top >= viewBottom) {
                return;
            }
            if (dirty.left < scrollX) {
                dirty.left = scrollX;
            }
            if (dirty.top < scrollY) {
                dirty.top = scrollY;
            }
            if (dirty.right > viewRight) {
                dirty.right = viewRight;
            }
            if (dirty.bottom > viewBottom) {
                dirty.bottom = viewBottom;
            }
            if (dirty.left >= dirty.right || dirty.top >= dirty.bottom) {
                return;
            }
            if ((long) dirty.width() * dirty.height() * 2 >= (long) width * height) {
                postInvalidateOnAnimation();
            } else {
                postInvalidateOnAnimation(dirty.left, dirty.top, dirty.right, dirty.bottom);
            }
        }
    };

    private boolean intersectsClip(RectF bounds) {
        return bounds != null && bounds.right > clipRect.left && bounds.left < clipRect.right
            && bounds.bottom > clipRect.top && bounds.top < clipRect.bottom;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.getClipBounds(clipRect);
        Page page;
        int current = binarySearchCurrentPage();
        if (oriention == VERTICAL && twoColumn && twoColumnRowHeight > 0f) {
            int firstRow = findRowForY(clipRect.top);
            int lastRow = findRowForY(clipRect.bottom - 1f);
            for (int row = firstRow; row <= lastRow; row++) {
                int leftIndex = row * 2;
                Page leftPage = pages.get(leftIndex);
                if (leftPage != null && leftPage.isVisible() && intersectsClip(leftPage.bounds)) {
                    leftPage.draw(canvas);
                }
                Page rightPage = pages.get(leftIndex + 1);
                if (rightPage != null && rightPage.isVisible() && intersectsClip(rightPage.bounds)) {
                    rightPage.draw(canvas);
                }
            }
        } else if (current == -1) {
            for (int i = 0; i < pages.size(); i++) {
                page = pages.valueAt(i);
                if (intersectsClip(page.bounds)) {
                    page.draw(canvas);
                }
            }
        } else {
            for (int i = current; i < pages.size(); i++) {
                page = pages.valueAt(i);
                if (page.isVisible()) {
                    if (intersectsClip(page.bounds)) {
                        page.draw(canvas);
                    }
                } else {
                    break;
                }
            }

            for (int i = current - 1; i >= 0; i--) {
                page = pages.valueAt(i);
                if (page.isVisible()) {
                    if (intersectsClip(page.bounds)) {
                        page.draw(canvas);
                    }
                } else {
                    break;
                }
            }
        }

        // 绘制选择区域和当前绘制的路径
        drawSelectionAndDrawing(canvas);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        float scrollScaleRatio = getScrollScaleRatio();
        invalidatePageSizes();
        invalidateScroll(scrollScaleRatio);
        inZoom = false;
        if (isInitialized) {
            scheduleViewportUpdate();
        }
    }

    void invalidatePageSizes() {
        if (!isInitialized) {
            return;
        }
        if (oriention == HORIZONTAL) {
            twoColumnRowHeight = 0f;
            widthAccum = 0;
            int height = getHeight();
            float zoom = zoomModel.getZoom();
            for (int i = 0; i < pages.size(); i++) {
                Page page = pages.get(i);
                float pageWidth = page.getPageWidth(height, zoom);
                page.setBounds(widthAccum, 0, widthAccum + pageWidth, height * zoom);
                widthAccum += pageWidth;
            }
        } else if (twoColumn) {
            int width = getWidth();
            if (width <= 0 || pages.size() == 0) {
                heightAccum = 0;
                twoColumnRowHeight = 0f;
                return;
            }
            float zoom = zoomModel.getZoom();
            float cellWidth = width / 2f * zoom;
            float referenceAspect = 1f;
            Page firstPage = pages.valueAt(0);
            if (firstPage != null && firstPage.getAspectRatio() > 0f) {
                referenceAspect = firstPage.getAspectRatio();
            }
            //所有行使用统一行高，随缩放变化，不做瀑布流
            float rowHeight = (width / 2f / referenceAspect) * zoom;
            twoColumnRowHeight = rowHeight;
            widthAccum = width * zoom;
            int count = pages.size();
            for (int i = 0; i < count; i++) {
                Page page = pages.get(i);
                int row = i / 2;
                int col = i % 2;
                float aspect = page.getAspectRatio();
                if (aspect <= 0f) {
                    aspect = referenceAspect;
                }
                float pageWidth;
                float pageHeight;
                if (aspect > referenceAspect) {
                    pageWidth = cellWidth;
                    pageHeight = cellWidth / aspect;
                } else {
                    pageHeight = rowHeight;
                    pageWidth = rowHeight * aspect;
                }
                float rowTop = row * rowHeight;
                float left = col * cellWidth + (cellWidth - pageWidth) / 2f;
                float top = rowTop + (rowHeight - pageHeight) / 2f;
                page.setBounds(left, top, left + pageWidth, top + pageHeight);
            }
            int rowCount = (count + 1) / 2;
            heightAccum = rowCount * rowHeight;
        } else {
            twoColumnRowHeight = 0f;
            heightAccum = 0;
            int width = getWidth();
            float zoom = zoomModel.getZoom();
            for (int i = 0; i < pages.size(); i++) {
                Page page = pages.get(i);
                float pageHeight = page.getPageHeight(width, zoom);
                page.setBounds(0, heightAccum, width * zoom, heightAccum + pageHeight);
                heightAccum += pageHeight;
            }
        }
    }

    private void invalidateScroll(float ratio) {
        if (!isInitialized) {
            return;
        }
        stopScroller();
        final Page page = pages.get(0);
        if (page == null || page.bounds == null) {
            return;
        }
        if (pageToGoTo >= 0) {
            goToPageImpl(pageToGoTo);
        } else {
            scrollTo((int) (getScrollX() * ratio), (int) (getScrollY() * ratio));
        }
    }

    private float getScrollScaleRatio() {
        final Page page = pages.get(0);
        if (page == null || page.bounds == null) {
            return 0;
        }
        final float v = zoomModel.getZoom();
        if (oriention == HORIZONTAL) {
            return getHeight() * v / page.bounds.height();
        } else if (twoColumn) {
            return getWidth() / 2f * v / page.bounds.width();
        } else {
            return getWidth() * v / page.bounds.width();
        }
    }

    private void stopScroller() {
        cancelFling();
    }

    public ZoomModel getZoomModel() {
        return zoomModel;
    }

    public void scrollPage(int width, int height) {
        mCurrentFlingRunnable = new FlingRunnable();
        mCurrentFlingRunnable.startScroll(getScrollX(), getScrollY(), width, height, 0);
        post(mCurrentFlingRunnable);
        //Log.d(TAG, "height:" + height);
    }

    private Page tryHyperlink(MotionEvent e, Page page) {
        if (null != page) {
            // 使用Page的screenToPagePoint方法获取页面原始坐标
            float screenX = e.getX() + getScrollX();
            float screenY = e.getY() + getScrollY();
            PointF pagePoint = page.screenToPagePoint(screenX, screenY);
            float x = Math.abs(pagePoint.x);
            float y = Math.abs(pagePoint.y);

            //Log.d(TAG, String.format("scrollX:%s, scrollY:%s, scale:%s, zoom:%s, index:%s, e.x:%s, e.y:%s, bound:%s",
            //        scrollX, scrollY, scale, zoomModel.getZoom(), page.index, e.getX(), e.getY(), page.bounds.top));

            Hyperlink link = mapPointToPage(page, x, y);
            //Log.d(TAG, String.format("x:%s, y:%s, bounds:%s, link:%s, links:%s", x, y, page.bounds, link, page.links));
            if (link != null) {
                if (Hyperlink.LINKTYPE_URL == link.getLinkType()) {
                    openSystemBrowser(getContext(), link.getUrl());
                    return page;
                } else {
                    goToPage(link.getPage());
                    return page;
                }
            }
        }
        return null;
    }

    private Hyperlink mapPointToPage(Page page, Float atX, Float atY) {
        if (null == page.links) {
            return null;
        }
        for (Hyperlink hyper : page.links) {
            if (null != hyper.getBbox() && hyper.getBbox().contains(atX.intValue(), atY.intValue())) {
                return hyper;
            }
        }
        return null;
    }

    private void openSystemBrowser(Context context, String url) {
        if (context != null && !TextUtils.isEmpty(url)) {
            try {
                Intent intent = new Intent();
                intent.setAction(Intent.ACTION_VIEW);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                Uri uri = Uri.parse(url);
                intent.setData(uri);
                context.startActivity(intent);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
    }

    public Rect getBounds(Page page) {
        APage vuPage = decodeService.getAPage(page.index);
        return vuPage.getCropBounds();
    }

    public float calculateScale(Page page) {
        APage vuPage = decodeService.getAPage(page.index);
        if (oriention == VERTICAL) {
            if (page.bounds != null && page.bounds.width() > 0f) {
                float cropWidth = vuPage.getWidth(crop);
                if (cropWidth > 0f) {
                    return page.bounds.width() / cropWidth;
                }
            }
            float columnFactor = twoColumn ? 0.5f : 1f;
            return zoomModel.getZoom() * (columnFactor * getWidth() / vuPage.getWidth(crop));
        } else {
            if (page.bounds != null && page.bounds.height() > 0f) {
                float cropHeight = vuPage.getHeight(crop);
                if (cropHeight > 0f) {
                    return page.bounds.height() / cropHeight;
                }
            }
            return zoomModel.getZoom() * (1.0f * getHeight() / vuPage.getHeight(crop));
        }
    }

    public int getPageCount() {
        return decodeService.getPageCount();
    }

    public void applyFilter(int colorMode) {
        setFilter(colorMode);
        Page page;
        for (int i = 0; i < pages.size(); i++) {
            page = pages.valueAt(i);
            page.applyFilter(filter);
        }
    }

    public void setFilter(int colorMode) {
        float[] colorMatrix = ColorUtil.getColorMode(colorMode);
        if (null == colorMatrix) {
            filter = null;
        } else {
            filter = new ColorMatrixColorFilter(new ColorMatrix(colorMatrix));
        }
    }

    protected List<SearchResult> searchResults = new ArrayList<>();

    public void prev(String text) {
        int curr = getCurrentPage();
        SearchResult closest = getClosest(curr);

        if (closest != null) {
            if (closest.page == curr) {
                int index = searchResults.indexOf(closest);
                // 当前页刚好是某个搜索结果，尝试跳转到上一个
                if (index > 0) {
                    goToPage(searchResults.get(index - 1).page, 0, 0);
                } else {
                    Log.d(TAG, "已经是第一个搜索结果");
                }
            } else {
                goToPage(closest.page, 0, 0);
            }
        }
    }

    @Nullable
    private SearchResult getClosest(int curr) {
        SearchResult closest = null;
        int minDiff = Integer.MAX_VALUE;
        for (SearchResult result : searchResults) {
            int diff = Math.abs(result.page - curr);
            if (diff < minDiff) {
                minDiff = diff;
                closest = result;
            }
        }
        return closest;
    }

    public void next(String text) {
        int curr = getCurrentPage();
        SearchResult closest = getClosest(curr);
        if (closest != null) {
            if (closest.page == curr) {
                int index = searchResults.indexOf(closest);
                if (index < searchResults.size() - 1) {
                    goToPage(searchResults.get(index + 1).page, 0, 0);
                }
            } else {
                goToPage(closest.page, 0, 0);
            }
        }
    }

    public int getSpeakingPage() {
        return speakingPage;
    }

    public void setSpeakingPage(int speakingPage) {
        this.speakingPage = speakingPage;
    }

    public SearchResult getSearchResult(int index) {
        for (SearchResult result : searchResults) {
            if (result.page == index) {
                return result;
            }
        }
        return null;
    }

    public void clearSearch() {
        searchResults.clear();
        updatePageSearchBox();
    }

    private void updatePageSearchBox() {
        Page page;
        for (int i = 0; i < pages.size(); i++) {
            page = pages.valueAt(i);
            page.updatePageSearchBox();
        }
    }

    public void setSearchResult(List<SearchResult> searchResults) {
        this.searchResults = searchResults;
        updatePageSearchBox();
    }

    private float dragRemainderX;
    private float dragRemainderY;

    private class MySimpleOnGestureListener extends GestureDetector.SimpleOnGestureListener {

        @Override
        public boolean onSingleTapConfirmed(MotionEvent e) {
            if (ignoreNextTap) {
                ignoreNextTap = false;
                return true;
            }
            Page page = getEventPage(e);
            Page evPage = tryHyperlink(e, page);
            if (evPage != null) {
                return true;
            }
            if (null != docViewListener) {
                int index = 0;
                if (null != page) {
                    index = page.index;
                }
                docViewListener.onSingleTapConfirmed(e, index);
                return true;
            }

            return true;
        }

        @Override
        public boolean onDoubleTap(MotionEvent ev) {
            if (null != docViewListener) {
                Page page = getEventPage(ev);
                int index = 0;
                if (null != page) {
                    index = page.index;
                }
                docViewListener.onDoubleTap(ev, index);
            }
            return false;
        }

        public boolean onDown(MotionEvent ev) {
            ignoreNextTap = false;

            dragRemainderX = 0f;
            dragRemainderY = 0f;

            stopScroller();
            return true;
        }

        public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
            mCurrentFlingRunnable = new FlingRunnable();
            mCurrentFlingRunnable.fling(getScrollX(), getScrollY(), (int) -velocityX, (int) -velocityY, getLeftLimit(), getRightLimit(), getTopLimit(), getBottomLimit());
            post(mCurrentFlingRunnable);
            return true;
        }

        public void onLongPress(MotionEvent e) {
        }

        public boolean onScroll(MotionEvent ev, MotionEvent e2, float distanceX, float distanceY) {
            ignoreNextTap = false;

            float dx = distanceX + dragRemainderX;
            float dy = distanceY + dragRemainderY;

            int ix = (int) dx;
            int iy = (int) dy;

            dragRemainderX = dx - ix;
            dragRemainderY = dy - iy;

            if (ix != 0 || iy != 0) {
                scrollBy(ix, iy);
            }

            return true;
        }

        public void onShowPress(MotionEvent e) {
        }

        public boolean onSingleTapUp(MotionEvent e) {
            return false;
        }
    }
    //--------------------------------

    private FlingRunnable mCurrentFlingRunnable;

    // 选择模式处理方法
    private boolean handleSelectionDown(float x, float y) {
        if (hasSelectionHandles && selectedPage != null) {
            float contentX = x + getScrollX();
            float contentY = y + getScrollY();
            float startDistance = distanceToSelectionHandle(selectionStartHandleTip, true, contentX, contentY);
            float endDistance = distanceToSelectionHandle(selectionEndHandleTip, false, contentX, contentY);
            float hitRadius = 24f * getResources().getDisplayMetrics().density;
            boolean hitsStart = startDistance <= hitRadius;
            boolean hitsEnd = endDistance <= hitRadius;
            if (hitsStart || hitsEnd) {
                boolean dragStart = hitsStart && (!hitsEnd || startDistance <= endDistance);
                dismissSelectionToolbar();
                isSelecting = true;
                selectionDragMode = dragStart ? SELECTION_DRAG_START : SELECTION_DRAG_END;
                Log.d(TAG, "按住选择水滴: " + (dragStart ? "起点" : "终点"));
                return true;
            }
        }

        Page page = getEventPageFromScreen(x, y);
        if (page != null) {
            clearSelectionState();
            isSelecting = true;
            selectionDragMode = SELECTION_DRAG_NEW;
            selectedPage = page;
            PointF pagePoint = touchToPagePoint(page, x, y);
            pageSelectionStartX = pagePoint.x;
            pageSelectionStartY = pagePoint.y;
            pageSelectionEndX = pagePoint.x;
            pageSelectionEndY = pagePoint.y;
            page.clearTextSelection();

            Log.d(TAG, String.format("开始选择: 页面%d, 屏幕坐标(%.1f, %.1f), 页面原始坐标(%.1f, %.1f)",
                    page.index, x, y, pageSelectionStartX, pageSelectionStartY));
            invalidate();
            return true;
        }

        if (selectedPage != null || hasSelectionHandles) {
            clearSelection();
        }
        return false;
    }

    private boolean handleSelectionMove(float x, float y) {
        if (!isSelecting || selectedPage == null || selectionDragMode == SELECTION_DRAG_NONE) {
            return false;
        }

        PointF pagePoint = touchToPagePoint(selectedPage, x, y);
        if (selectionDragMode == SELECTION_DRAG_START) {
            pageSelectionStartX = pagePoint.x;
            pageSelectionStartY = pagePoint.y;
        } else {
            pageSelectionEndX = pagePoint.x;
            pageSelectionEndY = pagePoint.y;
        }

        updateSelectionRectsForPage();
        if (selectionDragMode == SELECTION_DRAG_START || selectionDragMode == SELECTION_DRAG_END) {
            boolean swapped = normalizeSelectionAnchors();
            if (swapped) {
                selectionDragMode = selectionDragMode == SELECTION_DRAG_START
                        ? SELECTION_DRAG_END : SELECTION_DRAG_START;
            }
        }

        invalidate();
        return true;
    }

    private boolean handleSelectionUp(boolean cancelled) {
        if (!isSelecting || selectedPage == null) {
            isSelecting = false;
            selectionDragMode = SELECTION_DRAG_NONE;
            return false;
        }

        int dragMode = selectionDragMode;
        isSelecting = false;
        selectionDragMode = SELECTION_DRAG_NONE;

        if (cancelled && dragMode == SELECTION_DRAG_NEW) {
            clearSelection();
            return true;
        }

        normalizeSelectionAnchors();
        if (!activeSelectionRects.isEmpty() && decodeService != null) {
            currentSelectedText = decodeService.getSelectedText(
                    selectedPage.index,
                    pageSelectionStartX, pageSelectionStartY,
                    pageSelectionEndX, pageSelectionEndY
            );
        } else {
            currentSelectedText = "";
        }

        if (TextUtils.isEmpty(currentSelectedText)) {
            clearSelection();
            return true;
        }

        Log.d(TAG, String.format("结束选择: 页面%d, 选择区域(%.1f, %.1f) -> (%.1f, %.1f), 选中文本: %s",
                selectedPage.index, pageSelectionStartX, pageSelectionStartY,
                pageSelectionEndX, pageSelectionEndY, currentSelectedText));

        invalidate();
        showSelectionToolbar();
        return true;
    }

    private PointF touchToPagePoint(Page page, float x, float y) {
        PointF pagePoint = page.screenToPagePoint(x + getScrollX(), y + getScrollY());
        if (decodeService != null) {
            APage aPage = decodeService.getAPage(page.index);
            if (aPage != null) {
                float width = aPage.getWidth(false);
                float height = aPage.getHeight(false);
                if (width > 0f) {
                    pagePoint.x = Math.max(0f, Math.min(width, pagePoint.x));
                }
                if (height > 0f) {
                    pagePoint.y = Math.max(0f, Math.min(height, pagePoint.y));
                }
            }
        }
        return pagePoint;
    }

    private void updateSelectionRectsForPage() {
        activePageSelectionRects.clear();
        activeSelectionRects.clear();
        hasSelectionHandles = false;
        if (selectedPage == null || decodeService == null) {
            if (selectedPage != null) {
                selectedPage.setSelectionRects(activeSelectionRects);
            }
            return;
        }

        List<RectF> pageRects = decodeService.getTextSelectionRects(
                selectedPage.index,
                pageSelectionStartX, pageSelectionStartY,
                pageSelectionEndX, pageSelectionEndY
        );
        if (pageRects != null && !pageRects.isEmpty()) {
            for (RectF pageRect : pageRects) {
                if (pageRect == null) {
                    continue;
                }
                RectF pageCopy = new RectF(pageRect);
                activePageSelectionRects.add(pageCopy);
                RectF contentRect = selectedPage.getPageRegion(selectedPage.bounds, new RectF(pageCopy));
                activeSelectionRects.add(contentRect);
            }
        }

        selectedPage.setSelectionRects(activeSelectionRects);
        updateSelectionHandlePositions();
    }

    private void updateSelectionHandlePositions() {
        if (activeSelectionRects.isEmpty()) {
            hasSelectionHandles = false;
            return;
        }
        RectF first = activeSelectionRects.get(0);
        RectF last = activeSelectionRects.get(activeSelectionRects.size() - 1);
        selectionStartHandleTip.set(first.left, first.bottom);
        selectionEndHandleTip.set(last.right, last.bottom);
        hasSelectionHandles = true;
    }

    /**
     * 保证 pageSelectionStart 对应文本顺序的起点，pageSelectionEnd 对应终点。
     * 拖动水滴越过另一侧时返回 true。
     */
    private boolean normalizeSelectionAnchors() {
        if (activePageSelectionRects.isEmpty()) {
            return false;
        }
        RectF first = activePageSelectionRects.get(0);
        RectF last = activePageSelectionRects.get(activePageSelectionRects.size() - 1);
        boolean shouldSwap;
        if (first == last) {
            shouldSwap = pageSelectionStartX > pageSelectionEndX;
        } else {
            float startToFirst = distancePointToRect(pageSelectionStartX, pageSelectionStartY, first);
            float endToLast = distancePointToRect(pageSelectionEndX, pageSelectionEndY, last);
            float endToFirst = distancePointToRect(pageSelectionEndX, pageSelectionEndY, first);
            float startToLast = distancePointToRect(pageSelectionStartX, pageSelectionStartY, last);
            shouldSwap = (endToFirst + startToLast) < (startToFirst + endToLast);
        }

        if (shouldSwap) {
            float tmpX = pageSelectionStartX;
            float tmpY = pageSelectionStartY;
            pageSelectionStartX = pageSelectionEndX;
            pageSelectionStartY = pageSelectionEndY;
            pageSelectionEndX = tmpX;
            pageSelectionEndY = tmpY;
            return true;
        }
        return false;
    }

    private float distancePointToRect(float x, float y, RectF rect) {
        float dx = 0f;
        if (x < rect.left) {
            dx = rect.left - x;
        } else if (x > rect.right) {
            dx = x - rect.right;
        }
        float dy = 0f;
        if (y < rect.top) {
            dy = rect.top - y;
        } else if (y > rect.bottom) {
            dy = y - rect.bottom;
        }
        return (float) Math.hypot(dx, dy);
    }

    private void initSelectionHandlePaint() {
        if (selectionHandlePath != null) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        selectionHandleRadius = 6.5f * density;
        float r = selectionHandleRadius;
        selectionHandlePath = new Path();
        selectionHandlePath.moveTo(0f, 0f);
        selectionHandlePath.cubicTo(-r * 0.15f, r * 0.65f, -r, r * 0.85f, -r, r * 1.6f);
        selectionHandlePath.cubicTo(-r, r * 2.2f, -r * 0.55f, r * 2.65f, 0f, r * 2.65f);
        selectionHandlePath.cubicTo(r * 0.55f, r * 2.65f, r, r * 2.2f, r, r * 1.6f);
        selectionHandlePath.cubicTo(r, r * 0.85f, r * 0.15f, r * 0.65f, 0f, 0f);
        selectionHandlePath.close();

        selectionHandlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        selectionHandlePaint.setStyle(Paint.Style.FILL);
        selectionHandlePaint.setColor(Color.rgb(47, 128, 237));

        selectionHandleStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        selectionHandleStrokePaint.setStyle(Paint.Style.STROKE);
        selectionHandleStrokePaint.setStrokeWidth(1.2f * density);
        selectionHandleStrokePaint.setColor(Color.argb(204, 255, 255, 255));
    }

    private float distanceToSelectionHandle(PointF tip, boolean isStart, float x, float y) {
        initSelectionHandlePaint();
        float distance = (float) Math.hypot(x - tip.x, y - tip.y);
        double radians = Math.toRadians(isStart ? SELECTION_HANDLE_ANGLE : -SELECTION_HANDLE_ANGLE);
        float localY = selectionHandleRadius * 1.65f;
        float bulbX = tip.x - (float) (Math.sin(radians) * localY);
        float bulbY = tip.y + (float) (Math.cos(radians) * localY);
        float bulbDistance = (float) Math.hypot(x - bulbX, y - bulbY);
        return Math.min(distance, bulbDistance);
    }

    private void drawSelectionHandles(Canvas canvas) {
        if (!hasSelectionHandles) {
            return;
        }
        initSelectionHandlePaint();
        drawSingleSelectionHandle(canvas, selectionStartHandleTip, true);
        drawSingleSelectionHandle(canvas, selectionEndHandleTip, false);
    }

    private void drawSingleSelectionHandle(Canvas canvas, PointF tip, boolean isStart) {
        canvas.save();
        canvas.translate(tip.x, tip.y);
        canvas.rotate(isStart ? SELECTION_HANDLE_ANGLE : -SELECTION_HANDLE_ANGLE);
        canvas.drawPath(selectionHandlePath, selectionHandlePaint);
        canvas.drawPath(selectionHandlePath, selectionHandleStrokePaint);
        canvas.restore();
    }

    private void showSelectionToolbar() {
        if (TextUtils.isEmpty(currentSelectedText) || !hasSelectionHandles
                || getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        Context context = getContext();
        if (context == null) {
            return;
        }
        dismissSelectionToolbar();

        View content = LayoutInflater.from(context).inflate(R.layout.popup_text_selection, null);
        TextView copyButton = content.findViewById(R.id.btn_selection_copy);
        TextView cancelButton = content.findViewById(R.id.btn_selection_cancel);
        copyButton.setOnClickListener(v -> copySelectedText());
        cancelButton.setOnClickListener(v -> clearSelection());

        int widthSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        content.measure(widthSpec, heightSpec);
        int popupWidth = content.getMeasuredWidth();
        int popupHeight = content.getMeasuredHeight();

        PopupWindow popup = new PopupWindow(content, popupWidth, popupHeight, false);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setClippingEnabled(false);
        popup.setElevation(6f * getResources().getDisplayMetrics().density);
        selectionPopup = popup;
        showSelectionToolbarAt(popup, popupWidth, popupHeight);
    }

    private void showSelectionToolbarAt(PopupWindow popup, int popupWidth, int popupHeight) {
        if (activeSelectionRects.isEmpty()) {
            return;
        }
        float left = Float.MAX_VALUE;
        float top = Float.MAX_VALUE;
        float right = -Float.MAX_VALUE;
        float bottom = -Float.MAX_VALUE;
        for (RectF rect : activeSelectionRects) {
            left = Math.min(left, rect.left);
            top = Math.min(top, rect.top);
            right = Math.max(right, rect.right);
            bottom = Math.max(bottom, rect.bottom);
        }

        float density = getResources().getDisplayMetrics().density;
        float margin = 8f * density;
        float localLeft = left - getScrollX();
        float localRight = right - getScrollX();
        float localTop = top - getScrollY();
        float localBottom = bottom - getScrollY();

        float x = (localLeft + localRight) / 2f - popupWidth / 2f;
        float maxX = Math.max(margin, getWidth() - popupWidth - margin);
        x = Math.max(margin, Math.min(x, maxX));

        float y = localTop - popupHeight - margin;
        if (y < margin) {
            y = localBottom + margin;
        }
        float maxY = Math.max(margin, getHeight() - popupHeight - margin);
        if (y > maxY) {
            y = maxY;
        }
        if (y < margin) {
            y = margin;
        }

        popup.showAsDropDown(this, Math.round(x), Math.round(y - getHeight()));
    }

    private void dismissSelectionToolbar() {
        PopupWindow popup = selectionPopup;
        selectionPopup = null;
        if (popup != null) {
            try {
                if (popup.isShowing()) {
                    popup.dismiss();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void copySelectedText() {
        String text = currentSelectedText;
        if (!TextUtils.isEmpty(text)) {
            Context context = getContext();
            ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("selected_text", text));
                Toast.makeText(context, R.string.selection_copied, Toast.LENGTH_SHORT).show();
            }
        }
        clearSelection();
    }

    // 绘制模式处理方法
    private boolean handleDrawDown(float x, float y) {
        Page page = getEventPageFromScreen(x, y);
        if (page != null) {
            isDrawing = true;
            drawingPage = page;
            drawingPoints.clear();

            float screenX = x + getScrollX();
            float screenY = y + getScrollY();
            PointF relativePoint = page.screenToPageRelativePoint(screenX, screenY);
            PointF point = new PointF(relativePoint.x, relativePoint.y);
            drawingPoints.add(point);  // 起点

            Log.d(TAG, String.format("开始绘制: 页面%d, 模式%s, 相对坐标(%.3f, %.3f)",
                    page.index, pathConfig.getDrawType(), relativePoint.x, relativePoint.y));

            invalidate();
            return true;
        }
        return false;
    }

    private boolean handleDrawMove(float x, float y) {
        if (isDrawing && drawingPage != null) {
            float screenX = x + getScrollX();
            float screenY = y + getScrollY();
            PointF relativePoint = drawingPage.screenToPageRelativePoint(screenX, screenY);

            // LINE和CURVE模式都记录所有点
            PointF point = new PointF(relativePoint.x, relativePoint.y);
            drawingPoints.add(point);

            invalidate();
            return true;
        }
        return false;
    }

    private boolean handleDrawUp() {
        if (isDrawing && drawingPage != null && drawingPoints.size() > 1) {
            Log.d(TAG, String.format("结束绘制: 页面%d, 共%d个点, 模式%s",
                    drawingPage.index, drawingPoints.size(), pathConfig.getDrawType()));

            if (annotationManager != null) {
                try {
                    List<Offset> offsetList = new ArrayList<>();

                    if (pathConfig.getDrawType() == DrawType.LINE) {
                        // LINE模式: 计算水平或垂直线的终点
                        PointF startPoint = drawingPoints.get(0);
                        PointF endPoint = drawingPoints.get(drawingPoints.size() - 1);

                        // 判断主要方向（水平还是垂直）
                        float dx = Math.abs(endPoint.x - startPoint.x);
                        float dy = Math.abs(endPoint.y - startPoint.y);

                        PointF finalEndPoint = new PointF(endPoint.x, endPoint.y);
                        if (dx > dy) {
                            // 水平线：使用起点的y坐标
                            finalEndPoint.y = startPoint.y;
                        } else {
                            // 垂直线：使用起点的x坐标
                            finalEndPoint.x = startPoint.x;
                        }

                        offsetList.add(new Offset(startPoint.x, startPoint.y));
                        offsetList.add(new Offset(finalEndPoint.x, finalEndPoint.y));

                        Log.d(TAG, String.format("LINE模式: 起点(%.3f, %.3f), 终点(%.3f, %.3f), 方向=%s",
                                startPoint.x, startPoint.y, finalEndPoint.x, finalEndPoint.y, dx > dy ? "水平" : "垂直"));
                    } else {
                        // CURVE模式: 保存所有点
                        for (PointF point : drawingPoints) {
                            offsetList.add(new Offset(point.x, point.y));
                        }
                    }

                    AnnotationPath annotationPath = new AnnotationPath(
                            offsetList,
                            pathConfig
                    );

                    annotationManager.addPath(drawingPage.index, annotationPath);

                    Log.d(TAG, String.format("成功保存标注到AnnotationManager: 页面%d, 点数%d", drawingPage.index, offsetList.size()));
                } catch (Exception e) {
                    Log.e(TAG, "保存标注失败", e);
                    e.printStackTrace();
                }
            } else {
                Log.w(TAG, "AnnotationManager未设置,无法保存标注");
            }

            // 重置绘制状态
            isDrawing = false;
            drawingPage = null;
            drawingPoints.clear();
            invalidate();
            return true;
        }
        return false;
    }

    // 辅助方法：从屏幕坐标获取页面
    private Page getEventPageFromScreen(float screenX, float screenY) {
        MotionEvent event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, screenX, screenY, 0);
        Page page = getEventPage(event);
        event.recycle();
        return page;
    }

    // 绘制选择水滴和当前绘制路径
    private void drawSelectionAndDrawing(Canvas canvas) {
        if (hasSelectionHandles) {
            drawSelectionHandles(canvas);
        }

        if (isDrawing && drawingPage != null && drawingPoints.size() > 1) {
            drawCurrentPath(canvas);
        }
    }

    private void drawCurrentPath(Canvas canvas) {
        if (drawingPaint == null || drawingPoints.size() < 2) return;

        // 使用与 Page.getPageRegion 相同的坐标转换逻辑
        float scale = calculateScale(drawingPage);

        if (pathConfig.getDrawType() == DrawType.LINE) {
            // LINE模式: 绘制水平或垂直线，只使用起点和终点
            PointF startPoint = drawingPoints.get(0);
            PointF endPoint = drawingPoints.get(drawingPoints.size() - 1);

            // 计算水平或垂直线的终点（预览时也保持这个逻辑）
            float dx = Math.abs(endPoint.x - startPoint.x);
            float dy = Math.abs(endPoint.y - startPoint.y);

            PointF finalEndPoint = new PointF(endPoint.x, endPoint.y);
            if (dx > dy) {
                // 水平线：使用起点的y坐标
                finalEndPoint.y = startPoint.y;
            } else {
                // 垂直线：使用起点的x坐标
                finalEndPoint.x = startPoint.x;
            }

            // 将相对坐标转换为屏幕坐标（考虑缩放和滚动）
            PointF startScreen = convertRelativeToScreen(startPoint.x, startPoint.y, scale, drawPoint);
            PointF endScreen = convertRelativeToScreen(finalEndPoint.x, finalEndPoint.y, scale, drawPoint2);
            //Log.d(TAG, String.format("startX:%s, startY:%s, endX:%s, endY:%s", startScreen.x, startScreen.y, endScreen.x, endScreen.y));

            canvas.drawLine(startScreen.x, startScreen.y, endScreen.x, endScreen.y, drawingPaint);
        } else if (pathConfig.getDrawType() == DrawType.CURVE) {
            // CURVE模式: 绘制曲线
            drawPath.reset();

            PointF firstScreen = convertRelativeToScreen(drawingPoints.get(0).x, drawingPoints.get(0).y, scale, drawPoint);
            drawPath.moveTo(firstScreen.x, firstScreen.y);

            for (int i = 1; i < drawingPoints.size(); i++) {
                PointF screen = convertRelativeToScreen(drawingPoints.get(i).x, drawingPoints.get(i).y, scale, drawPoint);
                drawPath.lineTo(screen.x, screen.y);
            }

            canvas.drawPath(drawPath, drawingPaint);
        }
    }

    /**
     * 将页面相对坐标(0-1)转换为绘制坐标
     * 与 Page.getPageRegion 使用相同的转换逻辑
     * 在 DocumentView.onDraw 中调用时，返回相对于 pageBounds 的坐标（不包含滚动偏移）
     */
    private PointF convertRelativeToScreen(float relativeX, float relativeY, float scale) {
        return convertRelativeToScreen(relativeX, relativeY, scale, new PointF());
    }

    private PointF convertRelativeToScreen(float relativeX, float relativeY, float scale, PointF out) {
        // 获取原始页面尺寸
        APage vuPage = decodeService.getAPage(drawingPage.index);
        if (vuPage == null) {
            out.set(0, 0);
            return out;
        }

        // 将相对坐标转换为页面原始坐标
        float pageX = relativeX * vuPage.getWidth(false);
        float pageY = relativeY * vuPage.getHeight(false);

        // 处理切边
        if (crop) {
            Rect rect = getBounds(drawingPage);
            if (rect != null) {
                pageX -= rect.left;
                pageY -= rect.top;
            }
        }

        // 应用缩放
        float scaledX = pageX * scale;
        float scaledY = pageY * scale;

        // 转换为相对于 pageBounds 的坐标
        // 在 DocumentView.onDraw 中，canvas 已经自动处理了滚动，所以不需要减去 getScrollX/Y
        float resultX = scaledX + drawingPage.bounds.left;
        float resultY = scaledY + drawingPage.bounds.top;

        out.set(resultX, resultY);
        return out;
    }

    public void cancelFling() {
        if (null != mCurrentFlingRunnable) {
            mCurrentFlingRunnable.cancelFling();
            mCurrentFlingRunnable = null;
        }
    }

    private class FlingRunnable implements Runnable {

        public FlingRunnable() {
        }

        public void cancelFling() {
            scroller.forceFinished(true);
        }

        public void fling(int startX, int startY, int velocityX, int velocityY, int minX, int maxX, int minY, int maxY) {
            scroller.fling(startX, startY, velocityX, velocityY, minX, maxX, minY, maxY);
        }

        public void startScroll(int startX, int startY, int dx, int dy) {
            startScroll(startX, startY, dx, dy, 0);
        }

        public void startScroll(int startX, int startY, int dx, int dy, int duration) {
            if (duration == 0) {
                //先终止正在进行的惯性滑动,否则旧的FlingRunnable会继续推进同一个scroller把位置拉回去
                scroller.forceFinished(true);
                scrollBy(dx, dy);
                DocumentView.this.invalidate();
            } else {
                scroller.startScroll(startX, startY, dx, dy, duration);
            }
        }

        @Override
        public void run() {
            if (mCurrentFlingRunnable != this) {
                return;
            }

            // 不要先调用 isFinished()。
            // computeScrollOffset 必须有机会提交最后一帧。
            boolean more = scroller.computeScrollOffset();

            if (more) {
                scrollTo(
                    scroller.getCurrX(),
                    scroller.getCurrY()
                );

                if (!scroller.isFinished()) {
                    postOnAnimation(this);
                } else if (mCurrentFlingRunnable == this) {
                    mCurrentFlingRunnable = null;
                }
            } else {
                if (mCurrentFlingRunnable == this) {
                    mCurrentFlingRunnable = null;
                }
            }
        }
    }
}
