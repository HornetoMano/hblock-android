package br.felipe.hblock;

/**
 * Comparação de versões ("v1.10" > "1.9", "v1.0" == "1.0.0") para o botão
 * de atualização do app, que consulta a última release no GitHub.
 * Puro (sem Android), para poder ser testado na JVM.
 */
public final class VersionUtils {

    private VersionUtils() {
    }

    /** @return &lt;0 se a &lt; b, 0 se iguais, &gt;0 se a &gt; b (numérico por parte). */
    public static int compare(String a, String b) {
        int[] pa = parse(a);
        int[] pb = parse(b);
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) {
                return va < vb ? -1 : 1;
            }
        }
        return 0;
    }

    /** {@code true} se {@code latest} é estritamente mais nova que {@code current}. */
    public static boolean isNewer(String latest, String current) {
        return compare(latest, current) > 0;
    }

    /** Extrai os números de cada parte separada por ponto ("v1.2.3-beta" → [1,2,3]). */
    static int[] parse(String version) {
        if (version == null) {
            return new int[]{0};
        }
        String v = version.trim();
        if (v.isEmpty()) {
            return new int[]{0};
        }
        if ((v.charAt(0) == 'v' || v.charAt(0) == 'V') && v.length() > 1
                && Character.isDigit(v.charAt(1))) {
            v = v.substring(1);
        }
        String[] parts = v.split("[.]");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = leadingNumber(parts[i]);
        }
        return out;
    }

    private static int leadingNumber(String part) {
        int value = 0;
        boolean seenDigit = false;
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < '0' || c > '9') {
                break;
            }
            seenDigit = true;
            value = value * 10 + (c - '0');
            if (value > 999_999) { // trava contra overflow em tag malformada
                break;
            }
        }
        return seenDigit ? value : 0;
    }
}
