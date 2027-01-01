package owctest.tags;

import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.jsp.tagext.TagAttributeInfo;
import jakarta.servlet.jsp.tagext.TagData;
import jakarta.servlet.jsp.tagext.TagExtraInfo;
import jakarta.servlet.jsp.tagext.TagFileInfo;
import jakarta.servlet.jsp.tagext.TagInfo;
import jakarta.servlet.jsp.tagext.TagLibraryInfo;
import jakarta.servlet.jsp.tagext.ValidationMessage;

/**
 * Test TagExtraInfo 探针：校验容器在翻译期构造的 TagData / TagInfo / TagLibraryInfo 视图。
 * 所有结论通过静态字段回传给 JUnit（TEI 自身只返回 ValidationMessage）。
 */
public class TeiProbe extends TagExtraInfo {

    public static volatile boolean called;
    public static volatile boolean reject;
    public static volatile TagData lastData;
    public static volatile String failure;

    public static void reset() {
        called = false;
        reject = false;
        lastData = null;
        failure = null;
    }

    @Override
    public ValidationMessage[] validate(TagData tagData) {
        called = true;
        lastData = tagData;
        if (reject) {
            return new ValidationMessage[] {new ValidationMessage(tagData.getId(), "probe rejected")};
        }
        String msg = check(tagData);
        if (msg != null) {
            failure = msg;
            return new ValidationMessage[] {new ValidationMessage(tagData.getId(), msg)};
        }
        return null;
    }

    private String check(TagData data) {
        List<String> bad = new ArrayList<>();
        TagInfo ti = getTagInfo();
        if (ti == null) {
            return "getTagInfo() is null";
        }
        TagLibraryInfo tli = ti.getTagLibrary();
        if (tli == null) {
            return "getTagInfo().getTagLibrary() is null";
        }
        eq(bad, "tagName", "probe", ti.getTagName());
        eq(bad, "tagClassName", "owctest.tags.PrecompileEchoTag", ti.getTagClassName());
        eq(bad, "bodyContent", "JSP", ti.getBodyContent());
        eq(bad, "infoString", "probe tag", ti.getInfoString());
        eq(bad, "displayName", "Probe Tag", ti.getDisplayName());
        eq(bad, "smallIcon", "/s.png", ti.getSmallIcon());
        eq(bad, "largeIcon", "/l.png", ti.getLargeIcon());
        if (!ti.hasDynamicAttributes()) {
            bad.add("hasDynamicAttributes=false");
        }
        if (ti.getTagExtraInfo() != this) {
            bad.add("getTagExtraInfo() != this");
        }
        TagAttributeInfo[] attrs = ti.getAttributes();
        if (attrs == null || attrs.length != 3) {
            bad.add("attributes length=" + (attrs == null ? "null" : attrs.length));
        } else {
            for (TagAttributeInfo a : attrs) {
                switch (a.getName()) {
                    case "test" -> {
                        if (a.canBeRequestTime()) {
                            bad.add("test.canBeRequestTime=true (expected false)");
                        }
                        if (!a.isRequired()) {
                            bad.add("test.isRequired=false");
                        }
                        eq(bad, "test.type", "java.lang.String", a.getTypeName());
                    }
                    case "dynAttribute" -> {
                        if (!a.canBeRequestTime()) {
                            bad.add("dynAttribute.canBeRequestTime=false");
                        }
                        eq(bad, "dynAttribute.type", "java.lang.Integer", a.getTypeName());
                    }
                    case "fragAttribute" -> {
                        if (!a.isFragment()) {
                            bad.add("fragAttribute.isFragment=false");
                        }
                        eq(bad, "fragAttribute.type", "jakarta.servlet.jsp.tagext.JspFragment", a.getTypeName());
                        if (!a.canBeRequestTime()) {
                            bad.add("fragAttribute.canBeRequestTime=false");
                        }
                    }
                    default -> bad.add("unexpected attribute " + a.getName());
                }
            }
        }
        eq(bad, "tli.getURI", "http://example.test/probe", tli.getURI());
        eq(bad, "tli.getPrefixString", "p", tli.getPrefixString());
        eq(bad, "tli.getShortName", "probe", tli.getShortName());
        eq(bad, "tli.getReliableURN", "http://example.test/probe", tli.getReliableURN());
        eq(bad, "tli.getInfoString", "Probe Library", tli.getInfoString());
        eq(bad, "tli.getRequiredVersion", "3.0", tli.getRequiredVersion());
        TagInfo[] libTags = tli.getTags();
        if (libTags == null || libTags.length != 2) {
            bad.add("tli.getTags length=" + (libTags == null ? "null" : libTags.length));
        } else {
            TagInfo probe = tli.getTag("probe");
            TagInfo other = tli.getTag("other");
            if (probe == null || other == null) {
                bad.add("getTag(probe/other) null");
            } else {
                if (probe.getTagExtraInfo() == null) {
                    bad.add("getTag(probe).getTagExtraInfo()==null");
                }
                if (other.getTagExtraInfo() != null) {
                    bad.add("getTag(other).getTagExtraInfo()!=null");
                }
            }
        }
        TagFileInfo[] tfs = tli.getTagFiles();
        if (tfs == null || tfs.length != 1) {
            bad.add("tli.getTagFiles length=" + (tfs == null ? "null" : tfs.length));
        } else {
            eq(bad, "tagFile.name", "TF1", tfs[0].getName());
            eq(bad, "tagFile.path", "/WEB-INF/tags/probe/TF1.tag", tfs[0].getPath());
            TagInfo tfi = tfs[0].getTagInfo();
            if (tfi == null) {
                bad.add("tagFile TagInfo null");
            } else {
                eq(bad, "tagFile.displayName", "TF1 Display", tfi.getDisplayName());
                eq(bad, "tagFile.infoString", "Tag file description", tfi.getInfoString());
                eq(bad, "tagFile.smallIcon", "/tfs.png", tfi.getSmallIcon());
                eq(bad, "tagFile.bodyContent", "scriptless", tfi.getBodyContent());
                if (!tfi.hasDynamicAttributes()) {
                    bad.add("tagFile.hasDynamicAttributes=false");
                }
            }
        }
        if (tli.getTagFile("TF1") == null) {
            bad.add("tli.getTagFile(TF1)==null");
        }
        TagLibraryInfo[] all = tli.getTagLibraryInfos();
        if (all == null || all.length != 1 || all[0].getReliableURN() == null
                || !"http://example.test/probe".equals(all[0].getReliableURN())) {
            bad.add("getTagLibraryInfos() bad: " + (all == null ? "null" : all.length));
        }
        eq(bad, "data.test", "hello", (String) data.getAttribute("test"));
        if (data.getAttribute("dynAttribute") != TagData.REQUEST_TIME_VALUE) {
            bad.add("dynAttribute != REQUEST_TIME_VALUE: " + data.getAttribute("dynAttribute"));
        }
        if (data.getAttribute("fragAttribute") != TagData.REQUEST_TIME_VALUE) {
            bad.add("fragAttribute != REQUEST_TIME_VALUE: " + data.getAttribute("fragAttribute"));
        }
        if (data.getAttribute("missing") != null) {
            bad.add("missing should be null");
        }
        return bad.isEmpty() ? null : String.join("; ", bad);
    }

    private static void eq(List<String> bad, String what, String expected, String actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            bad.add(what + " expected [" + expected + "] got [" + actual + "]");
        }
    }
}
