package br.felipe.hblock;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.appcompat.app.AppCompatDelegate;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Download, persistência e acesso em memória à lista do hBlock e à lista
 * de permissão do usuário.
 *
 * <p>Arquivos (na pasta interna do app):
 * <ul>
 *   <li>{@code hblock_domains.txt} — um domínio bloqueado por linha, ordenado;</li>
 *   <li>{@code allowlist.txt} — domínios permitidos pelo usuário, um por linha.</li>
 * </ul>
 *
 * <p>A lista em memória é um {@code String[]} ordenado trocado de forma
 * atômica (volatile): quando uma atualização termina de baixar, o serviço
 * de VPN passa a usar a lista nova sem precisar reiniciar.
 *
 * <p>Threading: download e leitura do arquivo rodam em threads próprias;
 * callbacks são chamados na thread de fundo (quem chama posta na UI).
 */
public final class BlocklistStore {

    public static final String PREFS = "hblock_prefs";
    public static final String KEY_COUNT = "count";
    public static final String KEY_UPDATED_AT = "updated_at";
    public static final String KEY_UPSTREAM = "upstream_dns";
    public static final String KEY_THEME_MODE = "ui_theme_mode";
    public static final String KEY_LAST_ERROR = "last_error";
    public static final String KEY_LAST_STAGE = "last_start_stage";
    public static final String DEFAULT_UPSTREAM = "1.1.1.1";
    public static final String FALLBACK_UPSTREAM = "8.8.8.8";

    /** Tema: segue o modo escuro do aparelho. */
    public static final int THEME_SYSTEM = 0;
    /** Tema: sempre claro. */
    public static final int THEME_LIGHT = 1;
    /** Tema: sempre escuro. */
    public static final int THEME_DARK = 2;

    private static final String DOMAINS_FILE = "hblock_domains.txt";
    private static final String ALLOWLIST_FILE = "allowlist.txt";

    // Rede de segurança: se o download vier truncado/vazio, não trocamos
    // uma lista boa por uma lista inútil. A lista real isolada já tem
    // centenas de milhares de domínios.
    private static final int MIN_PLAUSIBLE_DOMAINS = 10_000;

    private static volatile String[] domains = new String[0];
    private static volatile Set<String> allowlist = Collections.emptySet();
    private static final AtomicBoolean downloading = new AtomicBoolean(false);
    private static final AtomicBoolean loading = new AtomicBoolean(false);

    private BlocklistStore() {
    }

    public interface Callback {
        /** Chamado na thread de fundo ao terminar (sucesso ou erro). */
        void onFinished(int domainCount, Exception error);

        /** Chamado na thread de fundo a cada bloco baixado (~50 mil linhas). */
        void onProgress(int domainsSoFar);
    }

    // ------------------------------------------------------------------
    // Acesso em memória (usado pelo HBlockVpnService a cada consulta DNS)
    // ------------------------------------------------------------------

    public static String[] getDomains() {
        return domains;
    }

    public static boolean isLoaded() {
        return domains.length > 0;
    }

    public static boolean isBlocked(String name) {
        if (DomainList.isAllowlisted(allowlist, name)) {
            return false;
        }
        return DomainList.isBlocked(domains, name);
    }

    public static Set<String> getAllowlist() {
        return allowlist;
    }

    // ------------------------------------------------------------------
    // Arquivos / preferências
    // ------------------------------------------------------------------

    static File domainsFile(Context ctx) {
        return new File(ctx.getFilesDir(), DOMAINS_FILE);
    }

    static File allowlistFile(Context ctx) {
        return new File(ctx.getFilesDir(), ALLOWLIST_FILE);
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Quantidade de domínios da última lista baixada (0 = nunca baixou). */
    public static int storedCount(Context ctx) {
        return prefs(ctx).getInt(KEY_COUNT, 0);
    }

    /** Quando a lista foi baixada (epoch ms, 0 = nunca). */
    public static long lastUpdated(Context ctx) {
        return prefs(ctx).getLong(KEY_UPDATED_AT, 0L);
    }

    public static String upstreamDns(Context ctx) {
        String v = prefs(ctx).getString(KEY_UPSTREAM, DEFAULT_UPSTREAM);
        return v != null && !v.trim().isEmpty() ? v.trim() : DEFAULT_UPSTREAM;
    }

    public static void setUpstreamDns(Context ctx, String ip) {
        prefs(ctx).edit().putString(KEY_UPSTREAM, ip.trim()).apply();
    }

    /** Modo de tema salvo (Sistema/Claro/Escuro). */
    public static int themeMode(Context ctx) {
        return prefs(ctx).getInt(KEY_THEME_MODE, THEME_SYSTEM);
    }

    public static void setThemeMode(Context ctx, int mode) {
        prefs(ctx).edit().putInt(KEY_THEME_MODE, mode).apply();
    }

    /** Mapeia o modo salvo para a constante do AppCompatDelegate. */
    public static int nightModeFor(int themeMode) {
        switch (themeMode) {
            case THEME_LIGHT:
                return AppCompatDelegate.MODE_NIGHT_NO;
            case THEME_DARK:
                return AppCompatDelegate.MODE_NIGHT_YES;
            default:
                return AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        }
    }

    /**
     * Último erro de ativação, persistido: se o serviço de VPN cair junto
     * com o processo, a tela ainda consegue mostrar o que aconteceu em
     * vez de apenas "não ativa".
     */
    public static void saveLastError(Context ctx, String error) {
        prefs(ctx).edit().putString(KEY_LAST_ERROR, error == null ? "" : error)
                .apply();
    }

    public static String savedLastError(Context ctx) {
        String v = prefs(ctx).getString(KEY_LAST_ERROR, "");
        return v == null ? "" : v;
    }

    /** Etapa da última tentativa de ativação (diagnóstico, persistido). */
    public static void saveLastStage(Context ctx, String stage) {
        prefs(ctx).edit().putString(KEY_LAST_STAGE, stage == null ? "" : stage)
                .apply();
    }

    public static String savedLastStage(Context ctx) {
        String v = prefs(ctx).getString(KEY_LAST_STAGE, "");
        return v == null ? "" : v;
    }

    // ------------------------------------------------------------------
    // Carga a partir do disco
    // ------------------------------------------------------------------

    /** Carrega lista + allowlist do disco. Retorna quantos domínios vieram. */
    public static synchronized int loadFromDisk(Context ctx) throws IOException {
        reloadAllowlist(ctx);
        File f = domainsFile(ctx);
        if (!f.exists()) {
            domains = new String[0];
            return 0;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            domains = DomainList.parse(reader);
        }
        return domains.length;
    }

    /** Como loadFromDisk, mas em segundo plano e uma única vez por vez. */
    public static void loadAsync(final Context ctx) {
        if (isLoaded() || !loading.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                loadFromDisk(ctx.getApplicationContext());
            } catch (Exception ignored) {
                // Sem lista em disco ainda: a UI mostra "nunca baixou".
            } finally {
                loading.set(false);
            }
        }, "hblock-load");
        t.setDaemon(true);
        t.start();
    }

    /** Garante lista em memória (lê do disco se precisar). Deve ser chamado fora da thread principal. */
    public static synchronized int ensureLoaded(Context ctx) throws IOException {
        if (!isLoaded()) {
            return loadFromDisk(ctx);
        }
        return domains.length;
    }

    // ------------------------------------------------------------------
    // Allowlist do usuário
    // ------------------------------------------------------------------

    public static synchronized void reloadAllowlist(Context ctx) throws IOException {
        File f = allowlistFile(ctx);
        Set<String> set = new LinkedHashSet<>();
        if (f.exists()) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String d = DomainList.parseLine(line);
                    // parseLine exige ponto; na allowlist vale o mesmo.
                    if (d != null) {
                        set.add(d);
                    }
                }
            }
        }
        allowlist = Collections.unmodifiableSet(set);
    }

    /** Adiciona um domínio à allowlist (persiste e recarrega na hora). */
    public static synchronized void addToAllowlist(Context ctx, String domain)
            throws IOException {
        String d = DomainList.normalize(domain);
        if (!DomainList.isValid(d)) {
            throw new IllegalArgumentException("Domínio inválido: " + domain);
        }
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(allowlistFile(ctx), true),
                StandardCharsets.UTF_8))) {
            w.write(d);
            w.write("\n");
        }
        reloadAllowlist(ctx);
    }

    public static synchronized void clearAllowlist(Context ctx) throws IOException {
        File f = allowlistFile(ctx);
        if (f.exists() && !f.delete()) {
            throw new IOException("Não foi possível apagar a allowlist.");
        }
        allowlist = Collections.emptySet();
    }

    // ------------------------------------------------------------------
    // Download da lista oficial do hBlock
    // ------------------------------------------------------------------

    /**
     * Baixa {@code hosts_domains.txt} do hBlock, valida, ordena, grava em
     * arquivo temporário e só então substitui a lista anterior (download
     * pela metade nunca quebra o bloqueio em andamento).
     */
    public static void downloadAsync(final Context ctx, final Callback callback) {
        if (!downloading.compareAndSet(false, true)) {
            if (callback != null) {
                callback.onFinished(domains.length,
                        new IOException("Já há um download em andamento."));
            }
            return;
        }
        final Context appCtx = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            Exception error = null;
            int count = domains.length;
            try {
                count = downloadBlocking(appCtx, callback);
            } catch (Exception e) {
                error = e;
            } finally {
                downloading.set(false);
            }
            if (callback != null) {
                callback.onFinished(count, error);
            }
        }, "hblock-download");
        t.setDaemon(true);
        t.start();
    }

    private static int downloadBlocking(Context ctx, Callback callback)
            throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(DomainList.SOURCE_URL).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(60_000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("User-Agent", "hBlock-Android/1.0");

            int status = conn.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("Servidor respondeu HTTP " + status);
            }

            List<String> collected = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int seen = 0;
                while ((line = reader.readLine()) != null) {
                    String d = DomainList.parseLine(line);
                    if (d != null) {
                        collected.add(d);
                        if (++seen % 50_000 == 0 && callback != null) {
                            callback.onProgress(seen);
                        }
                    }
                }
            }
            String[] parsed = DomainList.sortDedupe(collected);
            if (parsed.length < MIN_PLAUSIBLE_DOMAINS) {
                throw new IOException("Lista recebida pequena demais ("
                        + parsed.length + " domínios) — download abortado, "
                        + "lista anterior mantida.");
            }

            // Grava em arquivo temporário e troca atomicamente pela antiga.
            File tmp = new File(ctx.getFilesDir(), DOMAINS_FILE + ".tmp");
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
                for (String d : parsed) {
                    w.write(d);
                    w.write("\n");
                }
            }
            File dest = domainsFile(ctx);
            if (dest.exists() && !dest.delete()) {
                throw new IOException("Não foi possível substituir a lista antiga.");
            }
            if (!tmp.renameTo(dest)) {
                throw new IOException("Falha ao salvar a nova lista.");
            }

            domains = parsed;
            reloadAllowlist(ctx);
            prefs(ctx).edit()
                    .putInt(KEY_COUNT, parsed.length)
                    .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
                    .apply();
            return parsed.length;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
