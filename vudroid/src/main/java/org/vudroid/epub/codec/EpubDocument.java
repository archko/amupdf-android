package org.vudroid.epub.codec;

import com.artifex.mupdf.fitz.Document;

import org.vudroid.pdfdroid.codec.PdfDocument;

import cn.archko.pdf.core.App;
import cn.archko.pdf.core.common.Logcat;
import cn.archko.pdf.core.entity.ReflowStyle;
import cn.archko.pdf.core.utils.FontCSSGenerator;
import cn.archko.pdf.core.utils.Utils;

public class EpubDocument extends PdfDocument {

    public static float getDefFontSize() {
        return FontCSSGenerator.INSTANCE.getDefFontSize();
    }

    public static float getFontSize(String name) {
        return FontCSSGenerator.INSTANCE.getFontSize();
    }

    public static void setFontSize(String name, float size) {
        FontCSSGenerator.INSTANCE.setFontSize(size);
    }

    //"/sdcard/fonts/simsun.ttf"
    public static String getFontFace() {
        return FontCSSGenerator.INSTANCE.getFontFace();
    }

    public static void setFontFace(String name) {
        FontCSSGenerator.INSTANCE.setFontFace(name);
    }

    public boolean applyReflowStyle(ReflowStyle style) {
        Document doc = getDocument();
        if (doc == null || !doc.isReflowable()) {
            return false;
        }
        String css = FontCSSGenerator.INSTANCE.generateReflowCSS(style);
        Logcat.d("应用自定义CSS", css);
        doc.style(true, css);
        int w = Utils.getScreenWidthPixelWithOrientation(App.Companion.getInstance());
        int h = Utils.getScreenHeightPixelWithOrientation(App.Companion.getInstance());
        float fontSize = style.getFontSize() > 0f
                ? style.getFontSize() : FontCSSGenerator.INSTANCE.getDefFontSize();
        System.out.printf("relayout w:%s, h:%s, font:%s%n", w, h, fontSize);
        doc.layout(w, h, fontSize);
        return true;
    }

    public static EpubDocument openDocument(String fname, String pwd) {
        EpubDocument epubDocument = new EpubDocument();
        Document document = null;
        try {
            document = Document.openDocument(fname);
            if (document.isReflowable()) {
                // 生成并应用自定义字体CSS
                ReflowStyle style = FontCSSGenerator.INSTANCE.getReflowStyle();
                String css = FontCSSGenerator.INSTANCE.generateReflowCSS(style);
                Logcat.d("应用自定义CSS", css);
                document.style(true, css);
                int w = Utils.getScreenWidthPixelWithOrientation(App.Companion.getInstance());
                int h = Utils.getScreenHeightPixelWithOrientation(App.Companion.getInstance());
                float fontSize = style.getFontSize() > 0f
                        ? style.getFontSize() : FontCSSGenerator.INSTANCE.getDefFontSize();
                System.out.printf("w:%s, h:%s, font:%s, open:%s%n", w, h, fontSize, fname);
                document.layout(w, h, fontSize);
            }
            epubDocument.setDocument(document);
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
        return epubDocument;
    }
}
