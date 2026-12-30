package org.vudroid.core;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.text.TextPaint;

import org.vudroid.R;
import org.vudroid.core.codec.PageTextBox;
import org.vudroid.core.codec.SearchResult;

import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import cn.archko.pdf.core.cache.BitmapCache;
import cn.archko.pdf.core.common.AnnotationManager;
import cn.archko.pdf.core.entity.APage;
import cn.archko.pdf.core.entity.AnnotationPath;
import cn.archko.pdf.core.entity.DrawType;
import cn.archko.pdf.core.entity.Offset;
import cn.archko.pdf.core.entity.PathConfig;
import cn.archko.pdf.core.link.Hyperlink;

public class Page {
    final int index;
    RectF bounds;
    private DocumentView documentView;
    public List<Hyperlink> links;
    private final TextPaint textPaint = textPaint();
    private Paint fillPaint = null;
    private final Paint strokePaint = strokePaint();
    private final Paint linkPaint = linkPaint();
    private final Paint searchPaint = searchPaint();
    private RectF speakingRect = new RectF();
    private final Paint speakingPaint = speakingPaint();
    private final Paint annotationPaint = new Paint();
    private final Path annotationDrawPath = new Path();
    private final Matrix regionMatrix = new Matrix();
    private final Matrix targetMatrix = new Matrix();
    private final PointF pointScratch = new PointF();
    private final PointF pointScratch2 = new PointF();
    private final Rect thumbSrcRect = new Rect();
    private final Rect thumbDstRect = new Rect();
    private List<RectF> linkRects;
    private List<Hyperlink> linkRectsSource;
    private RectF linkRectsBounds;
    private boolean decodingNow;
    private Bitmap bitmap;
    private SoftReference<Bitmap> bitmapWeakReference;
    private boolean invalidateFlag;
    private boolean thumbChecked;
    protected boolean crop = true;
    private ColorFilter filter;
    private List<PageTextBox> searchBoxs;
    private List<RectF> searchRectFs;
    private final RectF searchRectFsBounds = new RectF();

    // 文本选择相关 - 由DocumentView通过DecodeService处理
    private List<RectF> selectionRects;
    private Paint selectionPaint;

    // LOD 分块：固定金字塔层级，按可见窗口维护 tile，不再递归分裂
    // 单块最大像素边长，避免超宽/超大页产生巨图导致 OOM
    private static final int TILE_MAX_PX = 1536;
    private final HashMap<Long, PageTreeNode> tileMap = new HashMap<>();
    private final List<PageTreeNode> visibleTiles = new ArrayList<>();
    // 层级切换时的旧层级过渡图，新层级就绪后释放
    private final List<PageTreeNode> fallbackTiles = new ArrayList<>();
    private int lodCols = 1;
    private int lodRows = 1;
    private int lodLevel = -1;
    private int lastRowStart = Integer.MIN_VALUE;
    private int lastRowEnd = Integer.MIN_VALUE;
    private int lastColStart = Integer.MIN_VALUE;
    private int lastColEnd = Integer.MIN_VALUE;
    private int tileCacheGeneration = Integer.MIN_VALUE;
    private int lodCacheViewWidth = -1;
    private int lodCacheViewHeight = -1;
    private int lodCacheOrientation = -1;
    private boolean lodCacheTwoColumn = false;
    private float lodCacheZoom = -1f;
    private float lodCacheCropWidth = -1f;
    private float lodCacheCropHeight = -1f;
    private int lodCachedLevel = -1;
    private int lodCachedCols = 1;
    private int lodCachedRows = 1;
    //首次加载或LOD切换时先显示缩略图/旧层级,等当前可见块全部就绪后再整体替换
    private boolean waitAllTiles = false;

    Page(DocumentView documentView, int index, boolean crop, ColorFilter filter) {
        this.documentView = documentView;
        this.index = index;
        this.crop = crop;
        this.filter = filter;
        fillPaint = fillPaint();
        initSelectionPaint();
    }

    private float aspectRatio;

    float getPageHeight(int mainWidth, float zoom) {
        return mainWidth / getAspectRatio() * zoom;
    }

    float getPageWidth(int mainHeight, float zoom) {
        return mainHeight * getAspectRatio() * zoom;
    }

    public int getTop() {
        return Math.round(bounds.top);
    }

    public int getBottom() {
        return Math.round(bounds.bottom);
    }

    public int getLeft() {
        return Math.round(bounds.left);
    }

    public int getRight() {
        return Math.round(bounds.right);
    }

    public void draw(Canvas canvas) {
        if (!isVisible()) {
            return;
        }
        boolean tilesReady = allVisibleTilesReady();
        if (tilesReady) {
            waitAllTiles = false;
        }
        if (!tilesReady) {
            //canvas.drawRect(bounds, fillPaint);
            Bitmap thumb = getBitmap();
            if (thumb != null && !thumb.isRecycled()) {
                thumbSrcRect.set(0, 0, thumb.getWidth(), thumb.getHeight());
                thumbDstRect.set((int) bounds.left, (int) bounds.top, (int) bounds.right, (int) bounds.bottom);
                canvas.drawBitmap(thumb, thumbSrcRect, thumbDstRect, fillPaint);
            } else {
                canvas.drawText("Page:" + (index + 1), bounds.centerX(), bounds.centerY(), textPaint);
            }
        }

        drawTiles(canvas, tilesReady);
        //canvas.drawLine(bounds.left, bounds.top, bounds.right, bounds.top, strokePaint);
        canvas.drawLine(bounds.left, bounds.bottom, bounds.right / 5, bounds.bottom, strokePaint);
        drawPageLinks(canvas);
        drawSearchResult(canvas);
        drawSpeaking(canvas);
        drawTextSelection(canvas); // 添加文本选择绘制
        drawAnnotations(canvas); // 添加标注绘制
    }

    protected String getKey() {
        return "page:" + index + "-" + crop + "-" + documentView.getCacheGeneration() + "-" + documentView.decodeService;
    }

    private Paint strokePaint() {
        final Paint paint = new Paint();
        paint.setColor(Color.BLACK);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2);
        return paint;
    }

    private Paint linkPaint() {
        final Paint paint = new Paint();
        paint.setColor(Color.parseColor("#80FFFF00"));
        paint.setStyle(Paint.Style.FILL);
        return paint;
    }

    private Paint searchPaint() {
        final Paint paint = new Paint();
        paint.setColor(Color.parseColor("#50FF9800"));
        paint.setStyle(Paint.Style.FILL);
        return paint;
    }

    private Paint speakingPaint() {
        final Paint paint = new Paint();
        paint.setColor(Color.RED);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(6);
        return paint;
    }

    private Paint fillPaint() {
        final Paint fillPaint = new Paint();
        fillPaint.setColor(Color.GRAY);
        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColorFilter(filter);
        fillPaint.setFilterBitmap(true);
        return fillPaint;
    }

    private Paint selectionPaint() {
        final Paint paint = new Paint();
        paint.setColor(Color.parseColor("#6633B5E5"));
        paint.setStyle(Paint.Style.FILL);
        return paint;
    }

    private void initSelectionPaint() {
        selectionPaint = selectionPaint();
        selectionRects = new ArrayList<>();
    }

    private TextPaint textPaint() {
        final TextPaint paint = new TextPaint();
        paint.setColor(Color.BLUE);
        paint.setAntiAlias(true);
        paint.setTextSize(40);
        paint.setTextAlign(Paint.Align.CENTER);
        return paint;
    }

    public void applyFilter(ColorFilter filter) {
        this.filter = filter;
        fillPaint.setColorFilter(filter);
        for (PageTreeNode tile : tileMap.values()) {
            tile.applyFilter(filter);
        }
        for (PageTreeNode tile : fallbackTiles) {
            tile.applyFilter(filter);
        }
    }

    public float getAspectRatio() {
        return aspectRatio;
    }

    public void setAspectRatio(float aspectRatio) {
        if (this.aspectRatio != aspectRatio) {
            float abs = Math.abs(aspectRatio - this.aspectRatio);
            boolean changed = this.aspectRatio != 0f && abs > 0.008;
            this.aspectRatio = aspectRatio;
            if (changed) {
                //Log.d("TAG", "setAspectRatio:" + this.aspectRatio + ", " + aspectRatio + ", " + abs);
                documentView.invalidatePageSizes();
            }
        }
    }

    public boolean isVisible() {
        if (null == bounds) {
            return false;
        }
        return RectF.intersects(documentView.getViewRect(), bounds);
    }

    public void setAspectRatio(int width, int height) {
        setAspectRatio(width * 1.0f / height);
    }

    void setBounds(RectF pageBounds) {
        setBounds(pageBounds.left, pageBounds.top, pageBounds.right, pageBounds.bottom);
    }

    void setBounds(float left, float top, float right, float bottom) {
        if (bounds == null) {
            bounds = new RectF(left, top, right, bottom);
        } else {
            if (bounds.left == left && bounds.top == top
                && bounds.right == right && bounds.bottom == bottom) {
                return;
            }
            bounds.set(left, top, right, bottom);
        }
        for (PageTreeNode tile : tileMap.values()) {
            tile.invalidateNodeBounds();
        }
        for (PageTreeNode tile : fallbackTiles) {
            tile.invalidateNodeBounds();
        }
    }

    public void updateVisibility() {
        if (null == bounds) { //tts后台滚动的时候会出现
            return;
        }

        if (isVisible()) {
            boolean noThumb = getBitmap() == null;
            if (!thumbChecked || (noThumb && !isDecodingNow() && !crop)) {
                thumbChecked = true;
                if (!noThumb && !invalidateFlag) {
                    restoreBitmapReference();
                } else if (!crop) {
                    decodePageThumb();
                }
            }
            updateLodTiles();
        } else {
            recycle();
        }
    }

    public void updatePageSearchBox() {
        searchBoxs = null;
        SearchResult result = documentView.getSearchResult(index);
        if (null != result && result.boxes != searchBoxs) {
            searchBoxs = result.boxes;
            initSearchRectFs(result.boxes);
        } else {
            searchBoxs = null;
            searchRectFs = null;
        }
    }

    private void initSearchRectFs(List<PageTextBox> boxes) {
        if (searchRectFs == null) {
            searchRectFs = new ArrayList<>();
        } else {
            searchRectFs.clear();
        }
        if (bounds == null) {
            return;
        }
        searchRectFsBounds.set(bounds);
        if (boxes != null && !boxes.isEmpty()) {
            for (PageTextBox rectF : boxes) {
                if (rectF.page == index) {
                    final RectF rect = getPageRegion(bounds, new RectF(rectF));
                    //Logcat.d(String.format("result:%s, rect:%s, %s", index, bounds, rectF));
                    searchRectFs.add(rect);
                }
            }
        }
    }

    void recycle() {
        stopDecodingThisNode();
        setBitmap(null);
        releaseTiles();
        thumbChecked = false;
    }

    public Bitmap getBitmap() {
        if (bitmap != null && !bitmap.isRecycled()) {
            return bitmap;
        }
        Bitmap softBitmap = bitmapWeakReference != null ? bitmapWeakReference.get() : null;
        if (softBitmap != null && !softBitmap.isRecycled()) {
            bitmap = softBitmap;
            return softBitmap;
        }
        Bitmap cached = BitmapCache.getInstance().getBitmap(getKey());
        if (cached != null) {
            bitmap = cached;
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

    private void restoreBitmapReference() {
        setBitmap(getBitmap());
    }

    private final DecodeService.DecodeCallback decodeCallback = new DecodeService.DecodeCallback() {
        @Override
        public void decodeComplete(Bitmap bitmap, boolean isThumb, Object args) {
            setBitmap(bitmap);
            invalidateFlag = false;
            setDecodingNow(false);
        }

        @Override
        public boolean shouldRender(int pageNumber, boolean isFullPage) {
            if (getLocalBitmap() != null) {
                return false;
            }
            //Log.d("TAG", "shouldRender:" + pageNumber);
            boolean isVisible = isVisible();
            if (!isVisible) {
                setBitmap(null);
                setDecodingNow(false);
            }
            return isVisible;
        }
    };

    private void decodePageThumb() {
        if (isDecodingNow()) {
            return;
        }
        setDecodingNow(true);
        documentView.decodeService.decodePage(
            getKey(),
            null,
            crop,
            index,
            decodeCallback,
            documentView.zoomModel.getZoom(),
            null);
    }

    /**
     * 预加载相邻页缩略图,只写入BitmapCache,不占用当前页的tile解码队列。
     * 翻页时底图已经就绪,不会先出现空白或逐块变清晰。
     */
    void preloadThumb() {
        if (crop || bounds == null || isDecodingNow()) {
            return;
        }
        if (BitmapCache.getInstance().getBitmap(getKey()) != null) {
            return;
        }
        thumbChecked = true;
        setDecodingNow(true);
        documentView.decodeService.decodePage(
            getKey(),
            null,
            false,
            index,
            preloadCallback,
            documentView.zoomModel.getZoom(),
            null);
    }

    private final DecodeService.DecodeCallback preloadCallback = new DecodeService.DecodeCallback() {
        @Override
        public void decodeComplete(Bitmap bitmap, boolean isThumb, Object args) {
            setDecodingNow(false);
            if (bitmap == null) {
                return;
            }
            if (isVisible()) {
                setBitmap(bitmap);
            }
        }

        @Override
        public boolean shouldRender(int pageNumber, boolean isFullPage) {
            return true;
        }
    };

    private void setBitmap(Bitmap newBitmap) {
        if (newBitmap == null ||
            (newBitmap != null && newBitmap.getWidth() == -1 && newBitmap.getHeight() == -1)) {
            if (bitmap != null) {
                bitmapWeakReference.clear();
            }
            bitmap = null;
            return;
        }

        if (bitmap != newBitmap) {
            if (bitmap != null) {
                //BitmapPool.getInstance().release(bitmap);
                bitmapWeakReference.clear();
            }
            bitmapWeakReference = new SoftReference<>(newBitmap);
            documentView.postInvalidateNode(bounds);

            bitmap = newBitmap;
        }
    }

    private boolean isDecodingNow() {
        return decodingNow;
    }

    private void setDecodingNow(boolean decodingNow) {
        if (this.decodingNow != decodingNow) {
            this.decodingNow = decodingNow;
        }
    }

    private void stopDecodingThisNode() {
        if (!isDecodingNow()) {
            return;
        }
        documentView.decodeService.stopDecoding(getKey());
        setDecodingNow(false);
    }

    public void invalidate() {
        if (isVisible()) {
            updateLodTiles();
        } else {
            recycle();
        }
    }

    private static long tileKey(int row, int col) {
        return ((long) row << 32) | (col & 0xffffffffL);
    }

    private static float clamp01(float value) {
        return value < 0f ? 0f : (value > 1f ? 1f : value);
    }

    /**
     * 根据当前缩放选择 LOD 层级，只为可见区域创建 tile。
     *
     * 层级按“单块最大边长 TILE_MAX_PX”计算，网格由层级决定而不是由布局尺寸决定，
     * 保证每块尺寸都在可控范围内，避免超宽/超大页一次性分配巨图；同一时刻只保留一个层级。
     */
    private void updateLodTiles() {
        if (bounds == null || bounds.width() <= 0f || bounds.height() <= 0f) {
            return;
        }

        int generation = documentView.getCacheGeneration();
        if (generation != tileCacheGeneration) {
            releaseTiles(false);
            resetLodCache();
            tileCacheGeneration = generation;
        }

        APage aPage = documentView.decodeService.getAPage(index);
        if (aPage == null) {
            return;
        }
        int viewWidth = documentView.getWidth();
        int viewHeight = documentView.getHeight();
        int orientation = documentView.getOriention();
        float zoom = documentView.zoomModel.getZoom();
        float cropWidth = aPage.getWidth(crop);
        float cropHeight = aPage.getHeight(crop);
        if (viewWidth <= 0 || viewHeight <= 0 || cropWidth <= 0f || cropHeight <= 0f) {
            return;
        }
        boolean twoColumn = documentView.isTwoColumn()
            && orientation == DocumentView.VERTICAL;
        if (viewWidth != lodCacheViewWidth || viewHeight != lodCacheViewHeight
            || orientation != lodCacheOrientation
            || twoColumn != lodCacheTwoColumn
            || zoom != lodCacheZoom
            || cropWidth != lodCacheCropWidth || cropHeight != lodCacheCropHeight) {
            int level = computeLodLevel();
            int[] grid = computeLodGrid(level);
            if (grid == null) {
                return;
            }
            lodCachedLevel = level;
            lodCachedCols = grid[0];
            lodCachedRows = grid[1];
            lodCacheViewWidth = viewWidth;
            lodCacheViewHeight = viewHeight;
            lodCacheOrientation = orientation;
            lodCacheTwoColumn = twoColumn;
            lodCacheZoom = zoom;
            lodCacheCropWidth = cropWidth;
            lodCacheCropHeight = cropHeight;
        }
        int level = lodCachedLevel;
        int cols = lodCachedCols;
        int rows = lodCachedRows;

        if (level != lodLevel || cols != lodCols || rows != lodRows) {
            switchLodLevel(level, cols, rows);
        }

        // 可见区域外的块不会创建，只保留窗口及外扩一圈的节点
        RectF view = documentView.getViewRect();
        float localLeft = clamp01((view.left - bounds.left) / bounds.width());
        float localRight = clamp01((view.right - bounds.left) / bounds.width());
        float localTop = clamp01((view.top - bounds.top) / bounds.height());
        float localBottom = clamp01((view.bottom - bounds.top) / bounds.height());

        int colStart = (int) Math.floor(localLeft * lodCols);
        int colEnd = (int) Math.ceil(localRight * lodCols) - 1;
        int rowStart = (int) Math.floor(localTop * lodRows);
        int rowEnd = (int) Math.ceil(localBottom * lodRows) - 1;
        colStart = Math.max(0, Math.min(colStart, lodCols - 1));
        colEnd = Math.max(0, Math.min(colEnd, lodCols - 1));
        rowStart = Math.max(0, Math.min(rowStart, lodRows - 1));
        rowEnd = Math.max(0, Math.min(rowEnd, lodRows - 1));

        if (colStart == lastColStart && colEnd == lastColEnd
            && rowStart == lastRowStart && rowEnd == lastRowEnd) {
            if (!fallbackTiles.isEmpty() && allVisibleTilesReady()) {
                releaseFallbackTiles();
            }
            return;
        }
        lastColStart = colStart;
        lastColEnd = colEnd;
        lastRowStart = rowStart;
        lastRowEnd = rowEnd;

        int retainColStart = Math.max(0, colStart - 1);
        int retainColEnd = Math.min(lodCols - 1, colEnd + 1);
        int retainRowStart = Math.max(0, rowStart - 1);
        int retainRowEnd = Math.min(lodRows - 1, rowEnd + 1);

        // 移除不再需要的 tile，图片仍保留在 LRU 缓存中
        if (!tileMap.isEmpty()) {
            Iterator<Map.Entry<Long, PageTreeNode>> iterator = tileMap.entrySet().iterator();
            while (iterator.hasNext()) {
                PageTreeNode tile = iterator.next().getValue();
                if (tile.row < retainRowStart || tile.row > retainRowEnd
                    || tile.col < retainColStart || tile.col > retainColEnd) {
                    tile.recycle();
                    iterator.remove();
                }
            }
        }

        visibleTiles.clear();
        float centerCol = ((view.centerX() - bounds.left) / bounds.width()) * lodCols - 0.5f;
        float centerRow = ((view.centerY() - bounds.top) / bounds.height()) * lodRows - 0.5f;
        for (int row = rowStart; row <= rowEnd; row++) {
            for (int col = colStart; col <= colEnd; col++) {
                long key = tileKey(row, col);
                PageTreeNode tile = tileMap.get(key);
                if (tile == null) {
                    RectF slice = new RectF(
                        col / (float) lodCols,
                        row / (float) lodRows,
                        (col + 1) / (float) lodCols,
                        (row + 1) / (float) lodRows);
                    tile = new PageTreeNode(documentView, slice, this, lodLevel, row, col, filter);
                    tileMap.put(key, tile);
                }
                float dc = col - centerCol;
                float dr = row - centerRow;
                tile.setDecodePriority((int) ((Math.abs(dc) + Math.abs(dr)) * 1000f));
                visibleTiles.add(tile);
            }
        }

        for (PageTreeNode tile : visibleTiles) {
            tile.updateVisibility();
        }

        if (!fallbackTiles.isEmpty() && allVisibleTilesReady()) {
            releaseFallbackTiles();
        }
    }

    private void resetLodCache() {
        lodCacheViewWidth = -1;
        lodCacheViewHeight = -1;
        lodCacheOrientation = -1;
        lodCacheTwoColumn = false;
        lodCacheZoom = -1f;
        lodCacheCropWidth = -1f;
        lodCacheCropHeight = -1f;
        lodCachedLevel = -1;
        lodCachedCols = 1;
        lodCachedRows = 1;
    }

    private int computeLodLevel() {
        APage aPage = documentView.decodeService.getAPage(index);
        if (aPage == null) {
            return -1;
        }
        int viewWidth = documentView.getWidth();
        int viewHeight = documentView.getHeight();
        if (viewWidth <= 0 || viewHeight <= 0) {
            return -1;
        }
        float cropWidth = aPage.getWidth(crop);
        float cropHeight = aPage.getHeight(crop);
        if (cropWidth <= 0f || cropHeight <= 0f) {
            return -1;
        }
        float displayScale = documentView.calculateScale(this);
        float maxPx = Math.max(cropWidth * displayScale, cropHeight * displayScale);
        if (maxPx <= 0f) {
            return -1;
        }
        //向上取整,保证当前层级的解码分辨率不低于显示分辨率,避免tile被放大后发虚
        double level = 2.0 * Math.log(maxPx / TILE_MAX_PX) / Math.log(2.0);
        return Math.max(0, (int) Math.ceil(level - 1e-6));
    }

    private int[] computeLodGrid(int level) {
        if (level < 0) {
            return null;
        }
        APage aPage = documentView.decodeService.getAPage(index);
        if (aPage == null) {
            return null;
        }
        float cropWidth = aPage.getWidth(crop);
        float cropHeight = aPage.getHeight(crop);
        float maxSide = Math.max(cropWidth, cropHeight);
        if (maxSide <= 0f) {
            return null;
        }
        double fullMaxPx = TILE_MAX_PX * Math.pow(2.0, level / 2.0);
        double scale = fullMaxPx / maxSide;
        int cols = Math.max(1, (int) Math.ceil(cropWidth * scale / TILE_MAX_PX));
        int rows = Math.max(1, (int) Math.ceil(cropHeight * scale / TILE_MAX_PX));
        return new int[]{cols, rows};
    }

    float getDecodeZoom(int level) {
        APage aPage = documentView.decodeService.getAPage(index);
        if (aPage == null || level < 0) {
            return 1f;
        }
        float cropWidth = aPage.getWidth(crop);
        float cropHeight = aPage.getHeight(crop);
        float maxSide = Math.max(cropWidth, cropHeight);
        if (maxSide <= 0f) {
            return 1f;
        }
        float canonicalScale = (float) (TILE_MAX_PX * Math.pow(2.0, level / 2.0) / maxSide);
        int viewWidth = documentView.getWidth();
        int viewHeight = documentView.getHeight();
        float baseScale;
        if (documentView.getOriention() == DocumentView.VERTICAL) {
            if (viewWidth <= 0) {
                return 1f;
            }
            baseScale = viewWidth / cropWidth;
        } else {
            if (viewHeight <= 0) {
                return 1f;
            }
            baseScale = viewHeight / cropHeight;
        }
        if (baseScale <= 0f) {
            return 1f;
        }
        return canonicalScale / baseScale;
    }

    private void switchLodLevel(int level, int cols, int rows) {
        //旧层级的已解码 tile 先作为过渡层，新层级全部就绪后再释放
        releaseFallbackTiles();
        Iterator<Map.Entry<Long, PageTreeNode>> oldIterator = tileMap.entrySet().iterator();
        while (oldIterator.hasNext()) {
            PageTreeNode tile = oldIterator.next().getValue();
            if (tile.hasBitmap()) {
                tile.invalidateNodeBounds();
                fallbackTiles.add(tile);
            } else {
                tile.recycle();
            }
            oldIterator.remove();
        }
        //只有首次加载(旧层级为-1)才等待全部可见tile;缩放切换时保留旧层级渐进替换,
        //避免缩放过程中整页在缩略图/新旧层级之间闪动
        boolean firstLoad = lodLevel < 0;
        visibleTiles.clear();
        lodCols = cols;
        lodRows = rows;
        lodLevel = level;
        waitAllTiles = !crop && firstLoad;
        lastRowStart = Integer.MIN_VALUE;
        lastRowEnd = Integer.MIN_VALUE;
        lastColStart = Integer.MIN_VALUE;
        lastColEnd = Integer.MIN_VALUE;
        //网格变化时先请求一次重绘，保证旧图/缩略图能继续显示
        documentView.postInvalidateNode(bounds);
    }

    private void drawTiles(Canvas canvas, boolean tilesReady) {
        if (!tilesReady) {
            for (PageTreeNode tile : fallbackTiles) {
                tile.draw(canvas);
            }
            if (waitAllTiles) {
                return;
            }
        }
        for (PageTreeNode tile : visibleTiles) {
            tile.draw(canvas);
        }
    }

    private boolean allVisibleTilesReady() {
        if (visibleTiles.isEmpty()) {
            return false;
        }
        for (PageTreeNode tile : visibleTiles) {
            if (!tile.hasBitmap()) {
                return false;
            }
        }
        return true;
    }

    void onTileReady() {
        if (!allVisibleTilesReady()) {
            return;
        }
        boolean needInvalidate = waitAllTiles || !fallbackTiles.isEmpty();
        waitAllTiles = false;
        if (!fallbackTiles.isEmpty()) {
            releaseFallbackTiles();
        }
        if (needInvalidate) {
            documentView.postInvalidateNode(bounds);
        }
    }

    private void releaseFallbackTiles() {
        for (PageTreeNode tile : fallbackTiles) {
            tile.recycle();
        }
        fallbackTiles.clear();
    }

    private void releaseTiles() {
        releaseTiles(true);
    }

    private void releaseTiles(boolean keepCache) {
        for (PageTreeNode tile : tileMap.values()) {
            if (keepCache) {
                tile.recycle();
            } else {
                tile.discard();
            }
        }
        tileMap.clear();
        visibleTiles.clear();
        for (PageTreeNode tile : fallbackTiles) {
            if (keepCache) {
                tile.recycle();
            } else {
                tile.discard();
            }
        }
        fallbackTiles.clear();
        waitAllTiles = false;
        lodCols = 1;
        lodRows = 1;
        lodLevel = -1;
        lastRowStart = Integer.MIN_VALUE;
        lastRowEnd = Integer.MIN_VALUE;
        lastColStart = Integer.MIN_VALUE;
        lastColEnd = Integer.MIN_VALUE;
    }

    private void drawPageLinks(Canvas canvas) {
        if (null == links || links.isEmpty()) {
            return;
        }
        if (linkRects == null || linkRectsSource != links
            || linkRectsBounds == null || !linkRectsBounds.equals(bounds)) {
            linkRectsSource = links;
            if (linkRectsBounds == null) {
                linkRectsBounds = new RectF();
            }
            if (bounds != null) {
                linkRectsBounds.set(bounds);
            }
            linkRects = new ArrayList<>(links.size());
            for (final Hyperlink link : links) {
                linkRects.add(getLinkSourceRect(bounds, link));
            }
        }

        int pageColor = documentView.getContext().getResources().getColor(R.color.link_page);
        int uriColor = documentView.getContext().getResources().getColor(R.color.link_uri);
        for (int i = 0; i < links.size(); i++) {
            final Hyperlink link = links.get(i);
            final RectF rect = linkRects.get(i);
            if (rect != null) {
                if (link.getLinkType() == Hyperlink.LINKTYPE_PAGE) {
                    linkPaint.setColor(pageColor);
                } else {
                    linkPaint.setColor(uriColor);
                }
                canvas.drawRect(rect, linkPaint);
            }
        }
    }

    private void drawSearchResult(Canvas canvas) {
        if (searchBoxs != null && bounds != null && !searchRectFsBounds.equals(bounds)) {
            initSearchRectFs(searchBoxs);
        }
        if (searchRectFs != null) {
            for (RectF rect : searchRectFs) {
                canvas.drawRect(rect, searchPaint);
            }
        }
    }

    private void drawSpeaking(Canvas canvas) {
        if (documentView.getSpeakingPage() == index) {
            speakingRect.set(bounds.left + 3, bounds.top + 3, bounds.right - 3, bounds.bottom - 3);
            canvas.drawRect(speakingRect, speakingPaint);
        }
    }

    public RectF getTargetRect(final RectF pageBounds, final RectF normalizedRect) {
        targetMatrix.reset();
        targetMatrix.postTranslate(pageBounds.left, pageBounds.top);

        final RectF targetRectF = new RectF();
        targetMatrix.mapRect(targetRectF, normalizedRect);

        //MathUtils.floor(targetRectF);

        return targetRectF;
    }

    public RectF getLinkSourceRect(final RectF pageBounds, final Hyperlink link) {
        if (link == null || link.getBbox() == null) {
            return null;
        }
        return getPageRegion(pageBounds, new RectF(link.getBbox()));
    }

    public RectF getPageRegion(final RectF pageBounds, final RectF sourceRect) {
        float scale = documentView.calculateScale(this);

        if (crop) {
            Rect rect = documentView.getBounds(this);
            if (null != rect) {
                sourceRect.offset(-rect.left, -rect.top);
            }
        }

        regionMatrix.reset();
        regionMatrix.postScale(scale, scale);
        regionMatrix.mapRect(sourceRect);

        return getTargetRect(pageBounds, sourceRect);
    }

    // 绘制标注
    private void drawAnnotations(Canvas canvas) {
        AnnotationManager annotationManager = documentView.annotationManager;
        if (annotationManager == null) {
            return;
        }

        // 获取当前页面的标注列表
        List<AnnotationPath> paths = annotationManager.getAnnotations().get(index);
        if (paths == null || paths.isEmpty()) {
            return;
        }

        // 绘制每个标注路径
        for (AnnotationPath annotationPath : paths) {
            drawSingleAnnotationPath(canvas, annotationPath);
        }
    }

    /**
     * 绘制单个标注路径
     */
    private void drawSingleAnnotationPath(Canvas canvas, AnnotationPath annotationPath) {
        List<Offset> points = annotationPath.getPoints();
        if (points == null || points.size() < 2) {
            return;
        }

        // 获取路径配置
        PathConfig config = annotationPath.getConfig();
        if (config == null) {
            return;
        }

        // 创建画笔
        annotationPaint.setColor(config.getColor());
        annotationPaint.setStrokeWidth(config.getStrokeWidth());
        annotationPaint.setStyle(Paint.Style.STROKE);
        annotationPaint.setAntiAlias(true);
        annotationPaint.setStrokeCap(Paint.Cap.ROUND);
        annotationPaint.setStrokeJoin(Paint.Join.ROUND);

        // 获取缩放因子
        float scale = documentView.calculateScale(this);

        // 根据绘制类型选择绘制方式
        DrawType drawType = config.getDrawType();
        if (drawType == DrawType.LINE && points.size() == 2) {
            // 直线绘制
            Offset startPoint = points.get(0);
            Offset endPoint = points.get(1);

            PointF startScreen = convertRelativeToScreen(startPoint.getX(), startPoint.getY(), scale, pointScratch);
            PointF endScreen = convertRelativeToScreen(endPoint.getX(), endPoint.getY(), scale, pointScratch2);

            canvas.drawLine(startScreen.x, startScreen.y, endScreen.x, endScreen.y, annotationPaint);
        } else {
            // 曲线绘制（默认）
            annotationDrawPath.reset();

            PointF firstScreen = convertRelativeToScreen(points.get(0).getX(), points.get(0).getY(), scale, pointScratch);
            annotationDrawPath.moveTo(firstScreen.x, firstScreen.y);

            for (int i = 1; i < points.size(); i++) {
                PointF screen = convertRelativeToScreen(points.get(i).getX(), points.get(i).getY(), scale, pointScratch);
                annotationDrawPath.lineTo(screen.x, screen.y);
            }

            canvas.drawPath(annotationDrawPath, annotationPaint);
        }
    }

    /**
     * 将页面相对坐标(0-1)转换为绘制坐标
     * 在 Page.draw() 中调用，返回相对于 pageBounds 的坐标（不包含滚动偏移）
     */
    private PointF convertRelativeToScreen(float relativeX, float relativeY, float scale) {
        return convertRelativeToScreen(relativeX, relativeY, scale, new PointF());
    }

    private PointF convertRelativeToScreen(float relativeX, float relativeY, float scale, PointF out) {
        // 获取原始页面尺寸
        APage vuPage = documentView.decodeService.getAPage(index);
        if (vuPage == null) {
            out.set(0, 0);
            return out;
        }

        // 将相对坐标转换为页面原始坐标
        float pageX = relativeX * vuPage.getWidth(false);
        float pageY = relativeY * vuPage.getHeight(false);

        // 处理切边
        if (crop && documentView.crop) {
            Rect rect = documentView.getBounds(this);
            if (rect != null) {
                pageX -= rect.left;
                pageY -= rect.top;
            }
        }

        // 应用缩放
        float scaledX = pageX * scale;
        float scaledY = pageY * scale;

        // 转换为相对于 pageBounds 的坐标
        // 在 Page.draw() 中，canvas 已经自动处理了滚动，所以不需要减去 getScrollX/Y
        float resultX = scaledX + bounds.left;
        float resultY = scaledY + bounds.top;

        out.set(resultX, resultY);
        return out;
    }

    public void setSelectionRects(List<RectF> rects) {
        if (selectionRects == null) {
            selectionRects = new ArrayList<>();
        } else {
            selectionRects.clear();
        }

        if (rects != null) {
            selectionRects.addAll(rects);
        }
    }

    public void clearTextSelection() {
        if (selectionRects != null) {
            selectionRects.clear();
        }
    }

    /**
     * 将屏幕坐标转换为页面原始坐标
     * 参考tryHyperlink中的坐标转换逻辑
     */
    public PointF screenToPagePoint(float screenX, float screenY) {
        // 获取缩放因子
        float scale = documentView.calculateScale(this);

        // 将屏幕坐标转换为相对于页面bounds的坐标，并除以缩放因子
        float x = (screenX - bounds.left) / scale;
        float y = (screenY - bounds.top) / scale;

        // 处理切边
        if (crop && documentView.crop) {
            Rect rect = documentView.getBounds(this);
            if (rect != null) {
                x += rect.left;
                y += rect.top;
            }
        }

        return new PointF(x, y);
    }

    /**
     * 将屏幕坐标转换为页面相对坐标（0-1范围）
     * 相对于原始页面尺寸
     */
    public PointF screenToPageRelativePoint(float screenX, float screenY) {
        // 首先获取页面原始坐标
        PointF pagePoint = screenToPagePoint(screenX, screenY);

        // 获取原始页面尺寸
        APage vuPage = documentView.decodeService.getAPage(index);
        if (vuPage == null) {
            return new PointF(0, 0);
        }

        // 转换为相对坐标（0-1）
        float relativeX = pagePoint.x / vuPage.getWidth(false);
        float relativeY = pagePoint.y / vuPage.getHeight(false);

        return new PointF(relativeX, relativeY);
    }

    private void drawTextSelection(Canvas canvas) {
        if (selectionRects == null || selectionRects.isEmpty() || selectionPaint == null) {
            return;
        }

        for (RectF rect : selectionRects) {
            canvas.drawRect(rect, selectionPaint);
        }
    }

    @Override
    public String toString() {
        return "Page{" +
            "index=" + index +
            ", bounds=" + bounds +
            ", tiles=" + tileMap.size() +
            ", lod=" + lodCols + "x" + lodRows +
            ", aspectRatio=" + aspectRatio +
            '}';
    }
}
