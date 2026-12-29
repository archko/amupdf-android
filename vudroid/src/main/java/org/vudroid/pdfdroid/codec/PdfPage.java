package org.vudroid.pdfdroid.codec;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.Log;

import com.artifex.mupdf.fitz.DisplayList;
import com.artifex.mupdf.fitz.Document;
import com.artifex.mupdf.fitz.Link;
import com.artifex.mupdf.fitz.Location;
import com.artifex.mupdf.fitz.Page;
import com.artifex.mupdf.fitz.Point;
import com.artifex.mupdf.fitz.Quad;
import com.artifex.mupdf.fitz.StructuredText;
import com.artifex.mupdf.fitz.android.AndroidDrawDevice;

import org.vudroid.core.codec.CodecPage;

import java.util.ArrayList;
import java.util.List;

import cn.archko.pdf.core.cache.BitmapPool;
import cn.archko.pdf.core.common.ParseTextMain;
import cn.archko.pdf.core.entity.ReflowBean;
import cn.archko.pdf.core.link.Hyperlink;

public class PdfPage implements CodecPage {

    private long pageHandle = -1;
    Page page;
    int pdfPageWidth;
    int pdfPageHeight;
    private Document doc;
    private DisplayList displayList;
    private final Object displayListLock = new Object();

    public PdfPage(Document core, long pageHandle) {
        this.pageHandle = pageHandle;
        this.doc = core;
    }

    public int getWidth() {
        //return (int) getMediaBox().width();
        if (pdfPageWidth == 0) {
            pdfPageWidth = (int) (page.getBounds().x1 - page.getBounds().x0);
        }
        return pdfPageWidth;
    }

    public int getHeight() {
        //return (int) getMediaBox().height();
        if (pdfPageHeight == 0) {
            pdfPageHeight = (int) (page.getBounds().y1 - page.getBounds().y0);
        }
        return pdfPageHeight;
    }

    public void loadPage(int pageno) {
        synchronized (displayListLock) {
            destroyDisplayListLocked();
            if (page != null) {
                page.destroy();
            }
            pageHandle = pageno;
            page = doc.loadPage(pageno);
        }
    }

    public void setPage(Page page) {
        synchronized (displayListLock) {
            destroyDisplayListLocked();
            this.page = page;
        }
    }

    private void destroyDisplayListLocked() {
        if (displayList != null) {
            try {
                displayList.destroy();
            } catch (Exception e) {
                Log.e("PdfPage", "destroy displayList error: " + e.getMessage());
            }
            displayList = null;
        }
    }

    /**
     * 页面内容或PDF注释发生变化时,需要让DisplayList失效,下次绘制时重新解析。
     */
    public void invalidateDisplayList() {
        synchronized (displayListLock) {
            destroyDisplayListLocked();
        }
    }

    public Page getPage() {
        return page;
    }

    public static PdfPage createPage(Document core, int pageno) {
        PdfPage pdfPage = new PdfPage(core, pageno);
        pdfPage.page = core.loadPage(pageno);
        return pdfPage;
    }

    /**
     * 解码
     *
     * @param width           一个页面的宽
     * @param height          一个页面的高
     * @param pageSliceBounds 每个页面的边框
     * @param scale           缩放级别
     * @return 位图
     */
    public Bitmap renderBitmap(Rect cropBound, int width, int height, RectF pageSliceBounds, float scale, boolean isTile) {
        //Matrix matrix=new Matrix();
        //matrix.postScale(width/getWidth(), -height/getHeight());
        //matrix.postTranslate(0, height);
        //matrix.postTranslate(-pageSliceBounds.left*width, -pageSliceBounds.top*height);
        //matrix.postScale(1/pageSliceBounds.width(), 1/pageSliceBounds.height());

        //如果页面的缩放为1,那么这时的pageW就是view的宽.
        int pageW = (int) (cropBound.width() * scale);
        int pageH = (int) (cropBound.height() * scale);
        //tile边界用同一条整数边计算,相邻tile共用边界,避免切块处出现1px错位/缝隙
        int tileLeft = Math.round(pageSliceBounds.left * pageW);
        int tileTop = Math.round(pageSliceBounds.top * pageH);
        int patchX = Math.round(cropBound.left * scale) + tileLeft;
        int patchY = Math.round(cropBound.top * scale) + tileTop;
        int tileWidth = Math.max(1, Math.round(pageSliceBounds.right * pageW) - tileLeft);
        int tileHeight = Math.max(1, Math.round(pageSliceBounds.bottom * pageH) - tileTop);
        Bitmap bitmap = BitmapPool.getInstance().acquire(tileWidth, tileHeight);

        //Log.d("TAG", String.format("page:%s, scale:%s, patchX:%s, patchY:%s, width:%s, height:%s, %s", pageHandle, scale, patchX, patchY, width, height, cropBound));

        if (pageHandle == -1) {
            return bitmap;
        }

        com.artifex.mupdf.fitz.Matrix ctm = new com.artifex.mupdf.fitz.Matrix(scale);
        AndroidDrawDevice dev = new AndroidDrawDevice(bitmap, patchX, patchY, 0, 0, tileWidth, tileHeight);

        try {
            synchronized (displayListLock) {
                if (displayList == null && page != null) {
                    try {
                        //true: 包含PDF自带的annotations,与page.run语义一致
                        displayList = page.toDisplayList(true);
                    } catch (Exception e) {
                        displayList = null;
                    }
                }
                //scissor是device空间,只绘制当前块覆盖的区域
                com.artifex.mupdf.fitz.Rect scissor =
                        new com.artifex.mupdf.fitz.Rect(patchX, patchY, patchX + tileWidth, patchY + tileHeight);
                if (displayList != null) {
                    displayList.run(dev, ctm, scissor, null);
                } else if (page != null) {
                    page.run(dev, ctm, null);
                }
            }
        } catch (Exception e) {
            Log.e("PdfPage", "render displayList error: " + e.getMessage());
        } finally {
            dev.close();
            dev.destroy();
        }

        return bitmap;
    }

    public List<Hyperlink> getPageLinks() {
        List<Hyperlink> hyperlinks = new ArrayList<>();
        Link[] links = page.getLinks();
        if (null != links) {
            for (Link link : links) {
                Hyperlink hyper = new Hyperlink();
                Location loc = doc.resolveLink(link);
                int page = doc.pageNumberFromLocation(loc);
                hyper.setPage(page);
                hyper.setBbox(new Rect((int) link.getBounds().x0, (int) link.getBounds().y0, (int) link.getBounds().x1, (int) link.getBounds().y1));

                if (page >= 0) {
                    hyper.setLinkType(Hyperlink.LINKTYPE_PAGE);
                } else {
                    hyper.setUrl(link.getURI());
                    hyper.setLinkType(Hyperlink.LINKTYPE_URL);
                }
                hyperlinks.add(hyper);
            }
        }

        return hyperlinks;
    }

    public List<ReflowBean> getReflowBean() {
        byte[] result = page.textAsText("preserve-whitespace,inhibit-spaces");
        if (null != result) {
            List<ReflowBean> reflowBeans = ParseTextMain.INSTANCE.parseAsTextList(result, (int) pageHandle);
            return reflowBeans;
        }

        return null;
    }

    public synchronized void recycle() {
        if (pageHandle >= 0) {
            pageHandle = -1;
            synchronized (displayListLock) {
                destroyDisplayListLocked();
                if (page != null) {
                    page.destroy();
                    page = null;
                }
            }
        }
    }

    @Override
    public boolean isRecycle() {
        return pageHandle == -1;
    }

    @Override
    protected void finalize() throws Throwable {
        recycle();
        super.finalize();
    }

    @Override
    public String getSelectedText(float startX, float startY, float endX, float endY) {
        try {
            if (page != null) {
                StructuredText structuredText = page.toStructuredText();
                if (structuredText != null) {
                    Point start = new Point(startX, startY);
                    Point end = new Point(endX, endY);
                    String selectedText = structuredText.copy(start, end);
                    return selectedText != null ? selectedText : "";
                }
            }
        } catch (Exception e) {
            Log.e("PdfPage", "getSelectedText error: " + e.getMessage());
        }
        return "";
    }

    @Override
    public List<RectF> getTextSelectionRects(float startX, float startY, float endX, float endY) {
        List<RectF> rects = new ArrayList<>();
        try {
            if (page != null) {
                StructuredText structuredText = page.toStructuredText();
                if (structuredText != null) {
                    Point start = new Point(startX, startY);
                    Point end = new Point(endX, endY);

                    Quad[] quads = structuredText.highlight(start, end);
                    if (quads != null) {
                        for (Quad quad : quads) {
                            com.artifex.mupdf.fitz.Rect rect = quad.toRect();
                            rects.add(new RectF(rect.x0, rect.y0, rect.x1, rect.y1));
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.e("PdfPage", "getTextSelectionRects error: " + e.getMessage());
        }
        return rects;
    }

    public Bitmap renderBitmap(int width, int height, RectF pageSliceBounds) {
        Matrix matrix = new Matrix();
        //matrix.postScale(width/getMediaBox().width(), -height/getMediaBox().height());
        matrix.postTranslate(0, height);
        matrix.postTranslate(-pageSliceBounds.left * width, -pageSliceBounds.top * height);
        matrix.postScale(1 / pageSliceBounds.width(), 1 / pageSliceBounds.height());
        return render(new Rect(0, 0, width, height), matrix);
    }

    public Bitmap render(Rect viewbox, Matrix matrix) {
        int[] mRect = new int[4];
        mRect[0] = viewbox.left;
        mRect[1] = viewbox.top;
        mRect[2] = viewbox.right;
        mRect[3] = viewbox.bottom;

        float[] matrixSource = new float[9];
        float[] matrixArray = new float[6];
        matrix.getValues(matrixSource);
        matrixArray[0] = matrixSource[0];
        matrixArray[1] = matrixSource[3];
        matrixArray[2] = matrixSource[1];
        matrixArray[3] = matrixSource[4];
        matrixArray[4] = matrixSource[2];
        matrixArray[5] = matrixSource[5];

        int width = viewbox.width();
        int height = viewbox.height();
        int[] bufferarray = new int[width * height];
        //nativeCreateView(docHandle, pageHandle, mRect, matrixArray, bufferarray);
        return Bitmap.createBitmap(bufferarray, width, height, Bitmap.Config.RGB_565);
    }

}
