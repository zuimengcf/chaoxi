package com.meng.audio;

import android.content.Context;
import android.os.Build;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Flexible QNN target catalog loaded from assets/qnn_targets.xml.
 *
 * Replaces the previously hard-coded SM8550 / HTP v73 contract. The XML defines:
 *  - each HTP runtime (four .so files + SHA-256),
 *  - each model profile with per-SoC variants (context binary name + SHA-256).
 * Device SoC is matched via {@link Build#SOC_MODEL} (API 31+), accepting either its numeric
 * model id or platform SoC label, to pick a variant.
 */
final class QnnTargetCatalog {

    static final class RuntimeDef {
        final int htpArch;
        final Map<String, String> libSha256 = new LinkedHashMap<>();
        RuntimeDef(int htpArch) { this.htpArch = htpArch; }
        String[] requiredFiles() {
            List<String> names = new ArrayList<>(libSha256.keySet());
            return names.toArray(new String[0]);
        }
    }

    static final class VariantDef {
        final int socModel;
        final int htpArch;
        final String socName;
        final String socLabel;
        final String contextBinary;
        final String contextSha256;
        VariantDef(int socModel, int htpArch, String socName, String socLabel,
                   String contextBinary, String contextSha256) {
            this.socModel = socModel;
            this.htpArch = htpArch;
            this.socName = socName;
            this.socLabel = socLabel;
            this.contextBinary = contextBinary;
            this.contextSha256 = contextSha256;
        }
    }

    static final class ProfileDef {
        final String id;
        final String displayName;
        final String graphName;
        final String primaryStem;
        final int nFft;
        final int hopLength;
        final int dimF;
        final int dimT;
        final float compensate;
        final boolean visible;
        final List<VariantDef> variants = new ArrayList<>();
        ProfileDef(String id, String displayName, String graphName, String primaryStem,
                   int nFft, int hopLength, int dimF, int dimT, float compensate, boolean visible) {
            this.id = id;
            this.displayName = displayName;
            this.graphName = graphName;
            this.primaryStem = primaryStem;
            this.nFft = nFft;
            this.hopLength = hopLength;
            this.dimF = dimF;
            this.dimT = dimT;
            this.compensate = compensate;
            this.visible = visible;
        }
    }

    private final Map<Integer, RuntimeDef> runtimes = new LinkedHashMap<>();
    private final List<ProfileDef> profiles = new ArrayList<>();
    private final List<ProfileDef> visibleProfiles = new ArrayList<>();
    private String parseError = "";

    static QnnTargetCatalog load(Context context) {
        QnnTargetCatalog catalog = new QnnTargetCatalog();
        try (InputStream input = context.getAssets().open("qnn_targets.xml")) {
            Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(input);
            Element root = doc.getDocumentElement();
            NodeList runtimeNodes = root.getElementsByTagName("runtime");
            for (int i = 0; i < runtimeNodes.getLength(); i++) {
                Element rt = (Element) runtimeNodes.item(i);
                int arch = Integer.parseInt(rt.getAttribute("htpArch"));
                RuntimeDef def = new RuntimeDef(arch);
                NodeList libs = rt.getElementsByTagName("lib");
                for (int j = 0; j < libs.getLength(); j++) {
                    Element lib = (Element) libs.item(j);
                    def.libSha256.put(lib.getAttribute("name"), lib.getAttribute("sha256"));
                }
                catalog.runtimes.put(arch, def);
            }
            NodeList profileNodes = root.getElementsByTagName("profile");
            for (int i = 0; i < profileNodes.getLength(); i++) {
                Element profileEl = (Element) profileNodes.item(i);
                ProfileDef def = new ProfileDef(
                        attr(profileEl, "id"),
                        attr(profileEl, "displayName"),
                        attr(profileEl, "graphName"),
                        attr(profileEl, "primaryStem"),
                        intAttr(profileEl, "nFft"),
                        intAttr(profileEl, "hopLength"),
                        intAttr(profileEl, "dimF"),
                        intAttr(profileEl, "dimT"),
                        Float.parseFloat(attr(profileEl, "compensate")),
                        Boolean.parseBoolean(attr(profileEl, "visible")));
                NodeList variantNodes = profileEl.getElementsByTagName("variant");
                for (int j = 0; j < variantNodes.getLength(); j++) {
                    Element v = (Element) variantNodes.item(j);
                    def.variants.add(new VariantDef(
                            intAttr(v, "socModel"),
                            intAttr(v, "htpArch"),
                            attr(v, "socName"),
                            attr(v, "socLabel"),
                            attr(v, "contextBinary"),
                            attr(v, "contextSha256")));
                }
                catalog.profiles.add(def);
                if (def.visible) catalog.visibleProfiles.add(def);
            }
            if (catalog.runtimes.isEmpty() || catalog.visibleProfiles.isEmpty()) {
                catalog.parseError = "qnn_targets.xml 未包含任何 runtime 或可见 profile";
            }
        } catch (Exception e) {
            catalog.parseError = "无法解析 qnn_targets.xml：" + e.getMessage();
        }
        return catalog;
    }

    private static String attr(Element el, String name) {
        String value = el.getAttribute(name);
        return value == null ? "" : value.trim();
    }

    private static int intAttr(Element el, String name) {
        return Integer.parseInt(attr(el, name));
    }

    boolean hasParseError() { return !parseError.isEmpty(); }
    String parseError() { return parseError; }

    RuntimeDef runtimeForArch(int htpArch) { return runtimes.get(htpArch); }
    RuntimeDef runtimeForVariant(VariantDef variant) { return runtimes.get(variant.htpArch); }
    List<ProfileDef> profiles() { return Collections.unmodifiableList(profiles); }
    List<ProfileDef> visibleProfiles() { return Collections.unmodifiableList(visibleProfiles); }
    ProfileDef profile(String id) {
        for (ProfileDef p : profiles) if (p.id.equals(id)) return p;
        return null;
    }

    /** Resolve the variant matching the current device SoC; null if unsupported. */
    VariantDef resolveDeviceVariant() {
        Object deviceSoc = currentSocModelValue();
        if (deviceSoc == null) return null;
        int socModel = 0;
        String socLabel = "";
        if (deviceSoc instanceof Number) {
            socModel = ((Number) deviceSoc).intValue();
        } else {
            String rawSoc = deviceSoc.toString().trim();
            if (rawSoc.isEmpty()) return null;
            try {
                socModel = Integer.parseInt(rawSoc);
            } catch (NumberFormatException ignored) {
                socLabel = rawSoc;
            }
        }
        for (ProfileDef p : profiles) {
            if (!p.visible) continue;
            for (VariantDef v : p.variants) {
                if ((socModel > 0 && v.socModel == socModel) ||
                        (!socLabel.isEmpty() && v.socLabel.equalsIgnoreCase(socLabel))) return v;
            }
        }
        return null;
    }

    private static Object currentSocModelValue() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                Object value = Build.class.getField("SOC_MODEL").get(null);
                if (value instanceof Number || value instanceof CharSequence) return value;
            }
        } catch (Exception ignored) { }
        return null;
    }
}
