package org.vudroid.core;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.text.TextUtils;
import android.util.Log;
import android.util.SparseArray;
import android.view.View;

import org.vudroid.core.codec.CodecContext;
import org.vudroid.core.codec.CodecDocument;
import org.vudroid.core.codec.CodecPage;
import org.vudroid.core.codec.OutlineLink;
import org.vudroid.djvudroid.codec.DjvuContext;
import org.vudroid.epub.codec.EpubContext;
import org.vudroid.pdfdroid.codec.PdfContext;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;

import cn.archko.pdf.core.cache.BitmapCache;
import cn.archko.pdf.core.cache.BitmapPool;
import cn.archko.pdf.core.cache.FetcherCache;
import cn.archko.pdf.core.common.APageSizeLoader;
import cn.archko.pdf.core.common.IntentFile;
import cn.archko.pdf.core.common.Logcat;
import cn.archko.pdf.core.entity.APage;
import cn.archko.pdf.core.entity.ReflowBean;
import cn.archko.pdf.core.utils.SmartCropUtils;

public class DecodeServiceBase implements DecodeService {
    private static final int PAGE_POOL_SIZE = 6;
    private static final int MSG_DECODE_START = 0;
    private static final int MSG_DECODE_SELECT = 1;
    private static final int MSG_DECODE_CANCEL = 2;
    private static final int MSG_DECODE_FINISH = 4;
    private static final int MSG_DECODE_TASK = 5;
    private CodecContext codecContext;

    private View containerView;
    private CodecDocument document;
    public static final String TAG = "DecodeService";
    private final HashMap<String, DecodeTask> nodeTasks = new HashMap<>(64, 0.75f);
    private final HashMap<String, DecodeTask> pageTasks = new HashMap<>(32, 0.75f);
    private final ConcurrentHashMap<String, DecodeTask> decodingTasks = new ConcurrentHashMap<>(2);
    private final List<DecodeTask> cropTasks = new ArrayList<>();
    private final SparseArray<SoftReference<CodecPage>> pages = new SparseArray<>();
    private final Queue<Integer> pageEvictionQueue = new LinkedList<>();
    private int oriention = DocumentView.VERTICAL;
    private boolean isRecycled;
    private Handler mHandler;
    private Handler mDecodeHandler;
    private final List<APage> aPageList = new ArrayList<>();
    private String path;
    private boolean cachePage = true;
    private boolean crop = false;
    private APageSizeLoader.PageSizeBean pageSizeBean;
    private final Handler.Callback mCallback = new Handler.Callback() {
        public boolean handleMessage(Message msg) {
            int what = msg.what;
            if (what == MSG_DECODE_START) {
                addDecodeTask(msg);
            } else if (what == MSG_DECODE_SELECT) {
                selectDecodeTask(msg);
            } else if (what == MSG_DECODE_CANCEL) {
                cancelDecodeTask(msg);
            }
            return true;
        }

        private void addDecodeTask(Message msg) {
            final DecodeTask decodeTask = (DecodeTask) msg.obj;
            if (decodeTask.type == DecodeTask.TYPE_PAGE) {
                DecodeTask old = pageTasks.put(decodeTask.decodeKey, decodeTask);
                if (old != null) {
                    Log.d(TAG, String.format("old page task:%s-%s", pageTasks.size(), old));
                }
            } else {
                DecodeTask old = nodeTasks.put(decodeTask.decodeKey, decodeTask);
                if (old != null) {
                    Log.d(TAG, String.format("old node task:%s-%s", nodeTasks.size(), old));
                }
            }
            if (pageTasks.size() + nodeTasks.size() <= 1) {
                mHandler.sendEmptyMessage(MSG_DECODE_SELECT);
            }
        }

        private void selectDecodeTask(Message msg) {
            if (isRecycled) {
                return;
            }

            if (!decodingTasks.isEmpty()) {
                Log.d(TAG, String.format("running task>1:%s-%s-%s", decodingTasks.size(), pageTasks.size(), nodeTasks.size()));
                return;
            }

            DecodeTask selectTask = null;
            if (!pageTasks.isEmpty()) {
                Map.Entry<String, DecodeTask> next = pageTasks.entrySet().iterator().next();
                if (null != next) {
                    selectTask = next.getValue();
                    pageTasks.remove(selectTask.decodeKey);
                }
            }
            if (selectTask == null) {
                if (!nodeTasks.isEmpty()) {
                    Map.Entry<String, DecodeTask> next = nodeTasks.entrySet().iterator().next();
                    if (null != next) {
                        selectTask = next.getValue();
                        nodeTasks.remove(selectTask.decodeKey);
                    }
                }
            }

            if (selectTask == null) {
                if (!cropTasks.isEmpty()) {
                    selectTask = cropTasks.remove(0);
                    //Log.d(TAG, String.format("no node, crop.task:%s-%s", cropTasks.size(), selectTask));
                    if (selectTask != null) {
                        decodingTasks.put(selectTask.decodeKey, selectTask);
                        mDecodeHandler.sendEmptyMessage(MSG_DECODE_TASK);
                    }
                }
                //Log.d(TAG, String.format("no task:%s-%s", pageTasks.size(), nodeTasks.size()));
            } else {
                decodingTasks.put(selectTask.decodeKey, selectTask);
                mDecodeHandler.sendEmptyMessage(MSG_DECODE_TASK);
            }
        }

        private void cancelDecodeTask(Message msg) {
            String key = (String) msg.obj;
            DecodeTask remove = pageTasks.remove(key);
            if (remove != null) {
                remove.decodeCallback.decodeComplete(null, true, key);
            } else {
                remove = nodeTasks.remove(key);
                if (remove != null) {
                    remove.decodeCallback.decodeComplete(null, false, key);
                }
            }
        }
    };
    private final Handler.Callback mDecodeCallback = new Handler.Callback() {
        public boolean handleMessage(Message msg) {
            DecodeTask selectTask = null;
            synchronized (decodingTasks) {
                if (!decodingTasks.isEmpty()) {
                    Map.Entry<String, DecodeTask> next = decodingTasks.entrySet().iterator().next();
                    if (null != next) {
                        selectTask = next.getValue();
                    }
                }
            }
            if (selectTask == null) {
                mHandler.sendEmptyMessage(MSG_DECODE_SELECT);
            } else {
                try {
                    if (selectTask.crop && null == selectTask.decodeCallback) {
                        processCropTask(selectTask);
                    } else {
                        Log.d(TAG, String.format("add task:%s-%s, %s-%s", selectTask.pageNumber, selectTask.crop, selectTask.decodeKey, selectTask.pageSliceBounds));
                        performDecode(selectTask);
                    }
                } catch (IOException e) {
                    Log.e(TAG, String.format("decode error:%s-%s", selectTask.pageNumber, selectTask.node));
                } finally {
                    decodingTasks.remove(selectTask.decodeKey);
                    mHandler.sendEmptyMessage(MSG_DECODE_SELECT);
                }
            }

            return true;
        }
    };

    public static CodecContext openContext(String path) {
        if (IntentFile.INSTANCE.isEpub(path) || IntentFile.INSTANCE.isMobi(path)
                || IntentFile.INSTANCE.isDocx(path) || IntentFile.INSTANCE.isAzw(path)
                || IntentFile.INSTANCE.isDoc(path)) {
            return new EpubContext();
        } else if (IntentFile.INSTANCE.isMuPdf(path)) {
            return new PdfContext();
        } else if (IntentFile.INSTANCE.isDjvu(path)) {
            return new DjvuContext();
        }
        return null;
    }

    public DecodeServiceBase(CodecContext codecContext) {
        this.codecContext = codecContext;
        if (null == codecContext) {
            return;
        }
        initDecodeThread();
    }

    private void initDecodeThread() {
        HandlerThread handlerThread = new HandlerThread("taskThread");
        handlerThread.start();
        mHandler = new Handler(handlerThread.getLooper(), mCallback);
        handlerThread = new HandlerThread("decodeThread");
        handlerThread.start();
        mDecodeHandler = new Handler(handlerThread.getLooper(), mDecodeCallback);
    }

    public void setContainerView(View containerView) {
        this.containerView = containerView;
    }

    private void cacheCoverIfNeeded() {
        try {
            if (null != BitmapCache.getInstance().getBitmap(path)) {
                return;
            }

            DecodeCallback callback = new DecodeCallback() {
                @Override
                public void decodeComplete(Bitmap bitmap, boolean isThumb, Object args) {
                    FetcherCache.Companion.cacheBitmap(path, bitmap);
                }

                @Override
                public boolean shouldRender(int pageNumber, boolean isFullPage) {
                    return true;
                }
            };
            DecodeTask task = new DecodeTask(null, false, 0, callback, 1f, path, null, 270, 40);
            CodecPage vuPage = getPage(0);
            decodeThumb(task, vuPage);
        } catch (Exception e) {
            Logcat.longLog(TAG, String.format("缓存封面失败:%s", e.getMessage()));
        }
    }

    public CodecDocument open(String path, boolean cachePage, boolean crop) {
        this.path = path;
        this.cachePage = cachePage;
        this.crop = crop;
        aPageList.clear();
        long start = System.currentTimeMillis();
        document = codecContext.openDocument(path);
        if (null == document) {
            return null;
        }
        int count = document.getPageCount();
        cacheCoverIfNeeded();
        APageSizeLoader.PageSizeBean psb = APageSizeLoader.INSTANCE.loadPageSizeFromFile(count, path);
        if (null != psb) {
            pageSizeBean = psb;
            aPageList.addAll(psb.getList());
            if (crop && cachePage) {
                createCropTasksForAllPages();
            }
            return document;
        } else {
            pageSizeBean = new APageSizeLoader.PageSizeBean();
            pageSizeBean.setList(aPageList);
            if (crop && cachePage) {
                createCropTasksForAllPages();
            }
        }
        try {
            for (int i = 0; i < count; i++) {
                CodecPage codecPage = document.getPage(i);
                APage aPage = new APage(i, codecPage.getWidth(), codecPage.getHeight(), 1f);
                aPageList.add(aPage);
                codecPage.recycle();
            }

            if (cachePage) {
                APageSizeLoader.INSTANCE.savePageSizeToFile(crop, path, aPageList);
            }
        } catch (Exception e) {
            Log.e(TAG, e.getMessage());
            path = null;
            aPageList.clear();
            cachePage = false;
        }
        Log.d(TAG, String.format("open.cos:%s", (System.currentTimeMillis() - start)));
        return document;
    }

    public APageSizeLoader.PageSizeBean getPageSizeBean() {
        return pageSizeBean;
    }

    @Override
    public void resetCrop() {
        for (var page : aPageList) {
            page.setCropBounds(null);
        }
        APageSizeLoader.INSTANCE.deletePageSizeFromFile(path);
    }

    private Rect cropPage(CodecPage vuPage) {
        int width = 300;
        float ratio = 1f * vuPage.getWidth() / width;
        int height = (int) (vuPage.getHeight() / ratio);
        Bitmap thumb = vuPage.renderBitmap(
                new Rect(0, 0, width, height),
                width,
                height,
                new RectF(0, 0, 1, 1),
                1 / ratio);

        Rect cropBounds = SmartCropUtils.INSTANCE.detectSmartCropBounds(thumb);
        BitmapPool.getInstance().release(thumb);

        int leftBound = (int) (cropBounds.left * ratio);
        int topBound = (int) (cropBounds.top * ratio);
        int resultW = (int) (cropBounds.width() * ratio);
        int resultH = (int) (cropBounds.height() * ratio);
        Rect rect = new Rect(leftBound, topBound, leftBound + resultW, topBound + resultH);
        return rect;
    }

    public CodecDocument getDocument() {
        return document;
    }

    public void setDocument(CodecDocument document) {
        this.document = document;
        if (null != mHandler) {
            mHandler.sendEmptyMessage(MSG_DECODE_FINISH);
            mHandler.getLooper().quit();
        }
        initDecodeThread();
    }

    public void decodePage(String decodeKey, PageTreeNode node, boolean crop, int pageNumber, final DecodeCallback decodeCallback, float zoom, RectF pageSliceBounds) {
        final DecodeTask decodeTask = new DecodeTask(node, crop, pageNumber, decodeCallback, zoom, decodeKey, pageSliceBounds, 0, 0f);
        Message message = Message.obtain();
        message.obj = decodeTask;
        message.what = MSG_DECODE_START;
        mHandler.sendMessage(message);
    }

    public void stopDecoding(String decodeKey) {
        if (isRecycled) {
            return;
        }
        pageTasks.remove(decodeKey);
        Message message = Message.obtain();
        message.obj = decodeKey;
        message.what = MSG_DECODE_CANCEL;
        mHandler.sendMessage(message);
    }

    private void performDecode(DecodeTask task) throws IOException {
        if (isRecycled || isTaskDead(task)) {
            return;
        }
        CodecPage vuPage = getPage(task.pageNumber);
        preloadNextPage(task.pageNumber);

        if (vuPage.isRecycle()) {
            vuPage.loadPage(task.pageNumber);
        }

        if (task.type == DecodeTask.TYPE_PAGE) {
            decodeThumb(task, vuPage);
            return;
        }

        //如果直接取,有可能在release池中,被换成其它的图片了
        Bitmap bitmap = null;//BitmapCache.getInstance().removeNode(task.decodeKey);
        if (null != bitmap) {
            finishDecoding(task, bitmap);
            return;
        }
        if (isTaskDead(task)) {
            return;
        }

        APage aPage = aPageList.get(task.pageNumber);

        if (null != task.node && task.node.page.links == null) {
            task.node.page.links = vuPage.getPageLinks();
        }

        //Log.d(TAG, String.format("renderBitmap:%s, slice:%s, rect:%s", task.pageNumber, task.pageSliceBounds, rect));
        Rect cropBounds;
        if (task.crop) {
            cropBounds = aPage.getCropBounds();
            if (cropBounds == null) {
                cropBounds = cropPage(vuPage);
                aPage.setCropBounds(cropBounds);
                //cropBounds = new Rect(0, 0, (int) aPage.getWidth(), (int) aPage.getHeight());
            }
        } else {
            cropBounds = new Rect(0, 0, (int) aPage.getWidth(), (int) aPage.getHeight());
        }

        //scale需要在切边后计算,否则缩放值是不对
        float scale = calculateScale(aPage, task.crop) * task.zoom;
        Rect rect = getScaledSize(task, aPage, scale, task.crop);
        bitmap = vuPage.renderBitmap(
                cropBounds,
                rect.width(), rect.height(), task.pageSliceBounds, scale);
        //if (null != bitmap) {
        //    BitmapCache.getInstance().addNodeBitmap(task.decodeKey, bitmap);
        //}
        if (isTaskDead(task)) {
            //Log.d(TAG, "decode bitmap dead:" + task);
            BitmapPool.getInstance().release(bitmap);
            return;
        }

        finishDecoding(task, bitmap);
    }

    private void decodeThumb(DecodeTask task, CodecPage vuPage) {
        Bitmap thumb = BitmapCache.getInstance().getBitmap(task.decodeKey);
        if (null != thumb) {
            updateThumb(task, thumb);
        } else {
            float xs = 1f;
            if (oriention == DocumentView.VERTICAL) {
                xs = 1.0f * getTargetWidth() / vuPage.getWidth() / 4;
            } else {
                xs = 1.0f * getTargetHeight() / vuPage.getHeight() / 4;
            }
            int width = (int) (xs * vuPage.getWidth());
            int height = (int) (xs * vuPage.getHeight());
            Log.d(TAG, String.format("decodeThumb:%s, w-h:%s-%s-%s, %s", task.pageNumber, width, height, xs, task.decodeKey));
            thumb = vuPage.renderBitmap(
                    new Rect(0, 0, vuPage.getWidth(), vuPage.getHeight()),
                    width,
                    height,
                    new RectF(0, 0, 1, 1),
                    xs);
            //PDFUtils.saveBitmapToFile(thumb, new File(Environment.getExternalStorageDirectory().getAbsolutePath() + "/book/" + task.pageNumber + "-" + System.currentTimeMillis() + ".png"));
            if (null != thumb) {
                BitmapCache.getInstance().addBitmap(task.decodeKey, thumb);
            }
            //if (isTaskDead(task)) {
            //    return;
            //}
            updateThumb(task, thumb);
        }
    }

    public Bitmap decodeThumb(int page) {
        APage aPage = aPageList.get(page);
        float scale = calculateScale(aPage, true) * 1;
        CodecPage vuPage = getPage(page);
        Rect rect = new Rect();
        rect.right = getScaledWidth(aPage, scale, true);
        rect.bottom = getScaledHeight(aPage, scale, true);

        Rect cropBounds = cropPage(vuPage);
        Bitmap thumb = vuPage.renderBitmap(
                cropBounds,
                rect.width(), rect.height(), new RectF(0, 0, 1.0f, 1.0f), scale);

        //Log.d(TAG, String.format("decodeThumb:%s, %s-%s-%s", page, scale, cropBounds, rect));
        return thumb;
    }

    Rect getScaledSize(final DecodeTask task, final APage vuPage, float scale, boolean crop) {
        Rect rect = new Rect();
        rect.right = getScaledWidth(task, vuPage, scale, crop);
        rect.bottom = getScaledHeight(task, vuPage, scale, crop);

        return rect;
    }

    private int getScaledHeight(DecodeTask task, APage vuPage, float scale, boolean crop) {
        return Math.round(getScaledHeight(vuPage, scale, crop) * task.pageSliceBounds.height());
    }

    private int getScaledWidth(DecodeTask task, APage vuPage, float scale, boolean crop) {
        return Math.round(getScaledWidth(vuPage, scale, crop) * task.pageSliceBounds.width());
    }

    private int getScaledHeight(APage vuPage, float scale, boolean crop) {
        return (int) (scale * vuPage.getHeight(crop));
    }

    private int getScaledWidth(APage vuPage, float scale, boolean crop) {
        return (int) (scale * vuPage.getWidth(crop));
    }

    private float calculateScale(APage codecPage, boolean crop) {
        if (oriention == DocumentView.VERTICAL) {
            return 1.0f * getTargetWidth() / codecPage.getWidth(crop);
        } else {
            return 1.0f * getTargetHeight() / codecPage.getHeight(crop);
        }
    }

    private void finishDecoding(DecodeTask task, Bitmap bitmap) {
        updateImage(task, bitmap);
        //stopDecoding(task.decodeKey);
    }

    private void preloadNextPage(int pageNumber) {
        final int nextPage = pageNumber + 1;
        if (nextPage >= getPageCount()) {
            return;
        }
        getPage(nextPage);
    }

    public CodecPage getPage(int pageIndex) {
        if (null == pages.get(pageIndex) || pages.get(pageIndex).get() == null) {
            pages.put(pageIndex, new SoftReference<>(document.getPage(pageIndex)));
            pageEvictionQueue.remove(pageIndex);
            pageEvictionQueue.offer(pageIndex);
            if (pageEvictionQueue.size() > PAGE_POOL_SIZE) {
                Integer evictedPageIndex = pageEvictionQueue.poll();
                CodecPage evictedPage = pages.get(evictedPageIndex).get();
                pages.remove(evictedPageIndex);
                if (evictedPage != null) {
                    evictedPage.recycle();
                }
            }
        }
        return pages.get(pageIndex).get();
    }

    public APage getAPage(int pageIndex) {
        return aPageList.get(pageIndex);
    }

    public List<OutlineLink> getOutlines() {
        return document.loadOutline();
    }

    public void setOriention(int oriention) {
        this.oriention = oriention;
    }

    private void createCropTasksForAllPages() {
        cropTasks.clear();
        for (int i = 0; i < aPageList.size(); i++) {
            APage page = aPageList.get(i);
            if (page.getCropBounds() == null) {
                String key = "";
                cropTasks.add(new DecodeTask(null, true, page.index, null, 1f, key, null, 0, 1f));
            }
        }
    }

    private void processCropTask(DecodeTask task) {
        if (isRecycled) {
            return;
        }

        CodecPage vuPage = getPage(task.pageNumber);
        APage aPage = aPageList.get(task.pageNumber);
        if (task.crop) {
            Rect cropBounds = aPage.getCropBounds();
            if (cropBounds == null) {
                cropBounds = cropPage(vuPage);
                aPage.setCropBounds(cropBounds);
                //Log.d(TAG, String.format("processCropTask:%s, %s", task.pageNumber, cropBounds));
            } else {
                //Log.d(TAG, String.format("don't processCropTask:%s", task.pageNumber));
            }
        }
        if (cropTasks.isEmpty()) {
            if (cachePage) {
                Log.d(TAG, String.format("processCropTask.save:%s->%s", task.pageNumber, aPageList.size()));
                APageSizeLoader.INSTANCE.savePageSizeToFile(this.crop, path, aPageList);
            }
        }
    }

    private int getTargetWidth() {
        return containerView.getWidth();
    }

    private int getTargetHeight() {
        return containerView.getHeight();
    }

    public int getEffectivePagesWidth(int index, boolean crop) {
        //final CodecPage page = getPage();
        final APage page = aPageList.get(index);
        return getScaledWidth(page, calculateScale(page, crop), crop);
    }

    public int getEffectivePagesHeight(int index, boolean crop) {
        //final CodecPage page = getPage(0);
        final APage page = aPageList.get(index);
        return getScaledHeight(page, calculateScale(page, crop), crop);
    }

    public int getPageWidth(int pageIndex, boolean crop) {
        //return getPage(pageIndex).getWidth();
        return (int) aPageList.get(pageIndex).getWidth(crop);
    }

    public int getPageHeight(int pageIndex, boolean crop) {
        //return getPage(pageIndex).getHeight();
        return (int) aPageList.get(pageIndex).getHeight(crop);
    }

    private void updateImage(final DecodeTask task, Bitmap bitmap) {
        task.decodeCallback.decodeComplete(bitmap, false, task.decodeKey);
    }

    private void updateThumb(final DecodeTask task, Bitmap bitmap) {
        task.decodeCallback.decodeComplete(bitmap, true, task.decodeKey);
    }

    private boolean skipInvisible(DecodeTask task, boolean isFullPage) {
        if (!task.decodeCallback.shouldRender(task.pageNumber, isFullPage)) {
            //Log.d(TAG, String.format("should not Render:%s- waiting:%s", task.pageNumber, decodingFutures.size()));
            stopDecoding(task.decodeKey);
            return true;
        }
        return false;
    }

    private boolean isTaskDead(DecodeTask task) {
        boolean isPage = task.type == DecodeTask.TYPE_PAGE;
        if (skipInvisible(task, isPage)) {
            return true;
        }
        return false;
    }

    public int getPageCount() {
        if (document == null) {
            return 0;
        }
        return document.getPageCount();
    }

    public void recycle() {
        Log.d(TAG, String.format("recycle:%s-%s, %s", cachePage, path, aPageList));

        if (cachePage && !TextUtils.isEmpty(path) && aPageList != null && !aPageList.isEmpty()) {
            APageSizeLoader.INSTANCE.savePageSizeToFile(this.crop, path, aPageList);
        }

        if (null != mHandler) {
            mHandler.sendEmptyMessage(MSG_DECODE_FINISH);
            mHandler.getLooper().quit();
        }
        if (null != mDecodeHandler) {
            mDecodeHandler.getLooper().quit();
        }
        synchronized (nodeTasks) {
            isRecycled = true;
        }
        for (String key : nodeTasks.keySet()) {
            stopDecoding(key);
        }
        new Thread(() -> {
            int len = pages.size();
            SoftReference<CodecPage> codecPageSoftReference;
            for (int i = 0; i < len; i++) {
                codecPageSoftReference = pages.valueAt(i);
                CodecPage page = codecPageSoftReference.get();
                if (page != null) {
                    page.recycle();
                }
            }
            if (null != document) {
                document.recycle();
            }
            if (null != codecContext) {
                codecContext.recycle();
            }
            BitmapPool.getInstance().clear();
        }).start();
    }

    //=========================

    @Override
    public String getSelectedText(int pageIndex, float startX, float startY, float endX, float endY) {
        try {
            CodecPage codecPage = getPage(pageIndex);
            if (codecPage == null) {
                Log.d(TAG, String.format("getSelectedText: 页面%d的CodecPage为空", pageIndex));
                return "";
            }

            // 直接调用接口方法
            String selectedText = codecPage.getSelectedText(startX, startY, endX, endY);
            Log.d(TAG, String.format("getSelectedText: 页面%d, 选中文本长度: %d",
                    pageIndex, selectedText != null ? selectedText.length() : 0));
            return selectedText;
        } catch (Exception e) {
            Log.e(TAG, "getSelectedText异常: " + e.getMessage());
            return "";
        }
    }

    @Override
    public List<String> getSelectedText(int startIndex, int endIndex) {
        List<String> list = new ArrayList<>();
        try {
            for (int i = startIndex; i <= endIndex; i++) {
                CodecPage codecPage = getPage(startIndex);
                if (codecPage == null) {
                    Log.d(TAG, String.format("getSelectedText: 页面%d的CodecPage为空", startIndex));
                    return list;
                }

                List<ReflowBean> reflowBeans = codecPage.getReflowBean();
                Log.d(TAG, String.format("page: 页面%d, 文本长度: %d",
                        startIndex, reflowBeans != null ? reflowBeans.size() : 0));
                StringBuilder sb = new StringBuilder();
                for (ReflowBean bean : reflowBeans) {
                    sb.append(bean.getData());
                }
                list.add(sb.toString());
            }
            return list;
        } catch (Exception e) {
            Log.e(TAG, "getSelectedText异常: " + e.getMessage());
            return list;
        }
    }

    @Override
    public List<RectF> getTextSelectionRects(int pageIndex, float startX, float startY, float endX, float endY) {
        List<RectF> rects = new ArrayList<>();
        try {
            CodecPage codecPage = getPage(pageIndex);
            if (codecPage == null) {
                Log.d(TAG, String.format("getTextSelectionRects: 页面%d的CodecPage为空", pageIndex));
                return rects;
            }

            // 直接调用接口方法
            rects = codecPage.getTextSelectionRects(startX, startY, endX, endY);
            Log.d(TAG, String.format("getTextSelectionRects: 页面%d, 找到%d个矩形区域",
                    pageIndex, rects.size()));
            return rects;
        } catch (Exception e) {
            Log.e(TAG, "getTextSelectionRects异常: " + e.getMessage());
            return rects;
        }
    }

}
