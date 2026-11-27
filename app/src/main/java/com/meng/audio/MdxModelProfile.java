package com.meng.audio;

/**
 * Flexible model profile resolved from {@link QnnTargetCatalog}.
 *
 * Each instance binds a model profile to a specific SoC variant and its HTP runtime,
 * so the app no longer hard-codes SM8550 / HTP v73. Values come from assets/qnn_targets.xml.
 */
final class MdxModelProfile {
    final String id;
    final String displayName;
    final String graphName;
    final String primaryStem;
    final int nFft;
    final int hopLength;
    final int dimF;
    final int dimT;
    final float compensate;
    final boolean demucs = false;

    // Bound SoC variant + HTP runtime.
    final QnnTargetCatalog.VariantDef variant;
    final QnnTargetCatalog.RuntimeDef runtime;

    MdxModelProfile(QnnTargetCatalog.ProfileDef def,
                    QnnTargetCatalog.VariantDef variant,
                    QnnTargetCatalog.RuntimeDef runtime) {
        this.id = def.id;
        this.displayName = def.displayName;
        this.graphName = def.graphName;
        this.primaryStem = def.primaryStem;
        this.nFft = def.nFft;
        this.hopLength = def.hopLength;
        this.dimF = def.dimF;
        this.dimT = def.dimT;
        this.compensate = def.compensate;
        this.variant = variant;
        this.runtime = runtime;
    }

    int socModel() { return variant.socModel; }
    int htpArch() { return variant.htpArch; }
    String socName() { return variant.socName; }
    String socLabel() { return variant.socLabel; }
    String contextBinaryFileName() { return variant.contextBinary; }
    String contextBinarySha256() { return variant.contextSha256; }
    String[] runtimeFiles() { return runtime.requiredFiles(); }
    String runtimeSha256(String fileName) { return runtime.libSha256.get(fileName); }

    String targetSummary() {
        return socName() + " / " + socLabel() + " · HTP v" + htpArch();
    }

    String geometrySummary() {
        return "graph=" + graphName + "; input/output=[1,4," + dimF + "," + dimT + "] FP32" +
                "; n_fft=" + nFft + "; hop=" + hopLength + "; compensation=" + compensate +
                "; primary=" + primaryStem + "; target=" + targetSummary();
    }

    @Override public String toString() { return displayName; }
}