package br.felipe.hblock;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.HashSet;

/**
 * Lista de domínios bloqueados do hBlock (pura, sem Android — testável na JVM).
 *
 * <p>Fonte oficial (nightly builds): {@code https://hblock.molinero.dev}
 * Projeto original: {@code https://github.com/hectorm/hblock}
 *
 * <p>São usados dois formatos gerados pelo hBlock:
 * <ul>
 *   <li>{@code hosts_domains.txt} — um domínio por linha (preferido, menor);</li>
 *   <li>{@code hosts} — formato hosts clássico ({@code 0.0.0.0 dominio}).</li>
 * </ul>
 *
 * <p>A lista é mantida <b>ordenada</b> em um {@code String[]} e consultada com
 * busca binária (sem HashSet gigante em memória permanente). São ~500 mil
 * domínios: busca binária custa ~19 comparações, irrelevante na taxa de DNS.
 *
 * <p>Semântica de bloqueio (diferente do arquivo hosts): além do domínio
 * exato, qualquer <b>subdomínio</b> de um domínio bloqueado também é
 * bloqueado (ex.: se {@code ads.exemplo.com} está na lista, consultas para
 * {@code x.ads.exemplo.com} também são). No arquivo hosts isso não acontece
 * porque cada subdomínio precisaria de uma linha própria — no DNS filtrado
 * essa herança é o comportamento esperado de bloqueadores tipo Blokada.
 */
public final class DomainList {

    /** Formato preferido do hBlock para este app: um domínio por linha. */
    public static final String SOURCE_URL =
            "https://hblock.molinero.dev/hosts_domains.txt";

    /** Formato hosts clássico do hBlock (aceito pelo parser, como reserva). */
    public static final String SOURCE_HOSTS_URL =
            "https://hblock.molinero.dev/hosts";

    // Nomes reservados que aparecem no cabeçalho do arquivo hosts e nunca
    // devem ser tratados como domínio bloqueável.
    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "localhost", "broadcasthost", "ip6-localhost", "ip6-loopback",
            "ip6-localnet", "ip6-mcastprefix", "ip6-allnodes",
            "ip6-allrouters", "ip6-allhosts"));

    private DomainList() {
    }

    /** Normaliza um nome de domínio para comparação. */
    public static String normalize(String domain) {
        if (domain == null) {
            return "";
        }
        String d = domain.trim().toLowerCase(Locale.ROOT);
        if (d.startsWith("*.")) {
            d = d.substring(2);
        }
        while (d.startsWith(".")) {
            d = d.substring(1);
        }
        while (d.endsWith(".")) {
            d = d.substring(0, d.length() - 1);
        }
        return d;
    }

    /**
     * Validação mínima de um nome para entrar na lista: precisa ter pelo
     * menos um ponto (nomes de um rótulo só são da rede local), caracteres
     * válidos e rótulos não vazios/não começando nem terminando com '-'.
     */
    public static boolean isValid(String domain) {
        if (domain == null || domain.isEmpty() || domain.length() > 253) {
            return false;
        }
        if (domain.indexOf('.') < 0) {
            return false;
        }
        if (domain.startsWith("-") || domain.endsWith("-")
                || domain.contains("..")) {
            return false;
        }
        for (int i = 0; i < domain.length(); i++) {
            char c = domain.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
            if (c == '.' && i > 0 && domain.charAt(i - 1) == '-') {
                return false;
            }
        }
        return true;
    }

    /**
     * Converte uma linha do hBlock em domínio, ou {@code null} se a linha
     * não representa um domínio bloqueável (comentário, cabeçalho reservado,
     * linha vazia...). Aceita "dominio" e "0.0.0.0 dominio" (formato hosts).
     */
    public static String parseLine(String rawLine) {
        if (rawLine == null) {
            return null;
        }
        String line = rawLine.trim();
        if (line.isEmpty() || line.startsWith("#")) {
            return null;
        }
        int hash = line.indexOf('#');
        if (hash >= 0) {
            line = line.substring(0, hash).trim();
            if (line.isEmpty()) {
                return null;
            }
        }
        String[] fields = line.split("\\s+");
        String candidate;
        if (fields.length == 1) {
            candidate = fields[0];
        } else {
            // Formato hosts: "IP dominio [aliases...]" — o 2º campo é o nome.
            candidate = fields[1];
        }
        candidate = normalize(candidate);
        if (candidate.isEmpty() || RESERVED.contains(candidate)
                || !isValid(candidate)) {
            return null;
        }
        return candidate;
    }

    /** Ordena e remove duplicados de uma lista de domínios já validados. */
    public static String[] sortDedupe(List<String> domains) {
        Collections.sort(domains);
        List<String> out = new ArrayList<>(domains.size());
        String prev = null;
        for (String d : domains) {
            if (!d.equals(prev)) {
                out.add(d);
                prev = d;
            }
        }
        return out.toArray(new String[0]);
    }

    /** Lê um fluxo no formato do hBlock e retorna a lista ordenada. */
    public static String[] parse(BufferedReader reader) throws IOException {
        List<String> domains = new ArrayList<>();
        String line;
        while ((line = reader.readLine()) != null) {
            String domain = parseLine(line);
            if (domain != null) {
                domains.add(domain);
            }
        }
        return sortDedupe(domains);
    }

    /** Busca exata (busca binária) em uma lista ordenada. */
    public static boolean contains(String[] sorted, String domain) {
        if (sorted == null || sorted.length == 0) {
            return false;
        }
        return Arrays.binarySearch(sorted, normalize(domain)) >= 0;
    }

    /**
     * {@code true} se o nome — ou qualquer domínio pai dele — está na lista.
     * Ex.: bloqueado={@code ads.exemplo.com} ⇒ {@code x.ads.exemplo.com} e o
     * próprio {@code ads.exemplo.com} são bloqueados, mas
     * {@code notads.exemplo.com} e {@code exemplo.com} não são.
     */
    public static boolean isBlocked(String[] sorted, String domain) {
        if (sorted == null || sorted.length == 0) {
            return false;
        }
        String d = normalize(domain);
        while (!d.isEmpty()) {
            if (contains(sorted, d)) {
                return true;
            }
            int dot = d.indexOf('.');
            if (dot < 0) {
                return false;
            }
            d = d.substring(dot + 1);
        }
        return false;
    }

    /**
     * {@code true} se o nome está na lista de permissão do usuário. Vale
     * também para subdomínios do domínio permitido (permitir
     * {@code exemplo.com} libera {@code x.exemplo.com}).
     */
    public static boolean isAllowlisted(Set<String> allowlist, String domain) {
        if (allowlist == null || allowlist.isEmpty()) {
            return false;
        }
        String d = normalize(domain);
        while (!d.isEmpty()) {
            if (allowlist.contains(d)) {
                return true;
            }
            int dot = d.indexOf('.');
            if (dot < 0) {
                return false;
            }
            d = d.substring(dot + 1);
        }
        return false;
    }
}
