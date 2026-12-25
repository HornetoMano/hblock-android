package br.felipe.hblock;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Tela única do hBlock Android: baixar/atualizar a lista, ativar/parar o
 * bloqueio (VPN local), ver estatísticas e gerenciar a allowlist.
 *
 * <p>Sem AndroidX: só framework do Android, para o APK ser pequeno e o
 * projeto compilar sem baixar dependências.
 */
public class MainActivity extends Activity {

    private static final int VPN_REQUEST = 1;

    // Tema: 0 = sistema (segue o modo escuro do aparelho), 1 = claro, 2 = escuro.
    private static final String KEY_THEME_MODE = "ui_theme_mode";
    private static final int THEME_SYSTEM = 0;
    private static final int THEME_LIGHT = 1;
    private static final int THEME_DARK = 2;

    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/HornetoMano/hblock-android/releases/latest";
    private static final String RELEASES_PAGE =
            "https://github.com/HornetoMano/hblock-android/releases/tag/";

    private TextView statusText;
    private TextView versionText;
    private TextView listInfoText;
    private TextView statsText;
    private TextView lastBlockedText;
    private TextView diagnosticText;
    private TextView errorText;
    private ProgressBar progressBar;
    private Button downloadButton;
    private Button toggleButton;
    private Button updateButton;
    private Button themeButton;
    private EditText upstreamEdit;
    private EditText allowEdit;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 600);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyThemeMode(getThemeMode());
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        versionText = findViewById(R.id.versionText);
        listInfoText = findViewById(R.id.listInfoText);
        statsText = findViewById(R.id.statsText);
        lastBlockedText = findViewById(R.id.lastBlockedText);
        diagnosticText = findViewById(R.id.diagnosticText);
        errorText = findViewById(R.id.errorText);
        progressBar = findViewById(R.id.progressBar);
        downloadButton = findViewById(R.id.downloadButton);
        toggleButton = findViewById(R.id.toggleButton);
        updateButton = findViewById(R.id.updateButton);
        themeButton = findViewById(R.id.themeButton);
        upstreamEdit = findViewById(R.id.upstreamEdit);
        allowEdit = findViewById(R.id.allowEdit);
        Button allowButton = findViewById(R.id.allowButton);
        Button clearAllowButton = findViewById(R.id.clearAllowButton);

        upstreamEdit.setText(BlocklistStore.upstreamDns(this));

        downloadButton.setOnClickListener(v -> startDownload());
        toggleButton.setOnClickListener(v -> toggleVpn());
        updateButton.setOnClickListener(v -> checkForUpdate());
        themeButton.setOnClickListener(v -> cycleThemeMode());
        allowButton.setOnClickListener(v -> addAllowlist());
        clearAllowButton.setOnClickListener(v -> clearAllowlist());

        // Se já existe lista baixada de outra sessão, pré-carrega em
        // segundo plano para o serviço subir na hora.
        if (BlocklistStore.storedCount(this) > 0) {
            BlocklistStore.loadAsync(this);
        }
        refreshUi();
    }

    // ------------------------------------------------------------------
    // Ações
    // ------------------------------------------------------------------

    private void startDownload() {
        downloadButton.setEnabled(false);
        progressBar.setVisibility(View.VISIBLE);
        BlocklistStore.downloadAsync(this, new BlocklistStore.Callback() {
            @Override
            public void onFinished(final int count, final Exception error) {
                runOnUiThread(() -> {
                    progressBar.setVisibility(View.GONE);
                    downloadButton.setEnabled(true);
                    if (error != null) {
                        Toast.makeText(MainActivity.this,
                                "Falha no download: " + error.getMessage(),
                                Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(MainActivity.this,
                                "Lista atualizada: " + formatNumber(count)
                                        + " domínios bloqueados.",
                                Toast.LENGTH_LONG).show();
                    }
                    refreshUi();
                });
            }

            @Override
            public void onProgress(final int domainsSoFar) {
                runOnUiThread(() -> listInfoText.setText(
                        "Baixando a lista do hBlock… " + formatNumber(domainsSoFar)
                                + " domínios até agora."));
            }
        });
    }

    private void toggleVpn() {
        if (HBlockVpnService.running) {
            stopVpn();
            return;
        }
        if (BlocklistStore.storedCount(this) == 0) {
            Toast.makeText(this,
                    "Primeiro baixe a lista do hBlock (botão acima).",
                    Toast.LENGTH_LONG).show();
            startDownload();
            return;
        }
        String upstream = upstreamEdit.getText().toString().trim();
        if (!isIpv4(upstream)) {
            Toast.makeText(this,
                    "DNS upstream inválido. Use um IPv4, ex.: 1.1.1.1",
                    Toast.LENGTH_LONG).show();
            return;
        }
        BlocklistStore.setUpstreamDns(this, upstream);

        Intent prepare = VpnService.prepare(this);
        if (prepare != null) {
            // O sistema pede confirmação da VPN na primeira vez (e se ela
            // tiver sido revogada nas configurações).
            startActivityForResult(prepare, VPN_REQUEST);
        } else {
            startVpn();
        }
    }

    private void startVpn() {
        Intent intent = new Intent(this, HBlockVpnService.class);
        intent.setAction(HBlockVpnService.ACTION_START);
        // Captura os DNS da rede atual ANTES de a VPN subir (depois disso
        // o DNS ativo passa a ser o nosso virtual). O serviço usa essa
        // lista como primeiro upstream dos domínios liberados.
        List<String> underlying =
                HBlockVpnService.captureUnderlyingDns(this);
        if (!underlying.isEmpty()) {
            intent.putExtra(HBlockVpnService.EXTRA_UNDERLYING_DNS,
                    underlying.toArray(new String[0]));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
        Toast.makeText(this, "Ativando o bloqueio hBlock…",
                Toast.LENGTH_SHORT).show();
        refreshUi();
    }

    private void stopVpn() {
        Intent intent = new Intent(this, HBlockVpnService.class);
        intent.setAction(HBlockVpnService.ACTION_STOP);
        startService(intent);
        refreshUi();
    }

    // ------------------------------------------------------------------
    // Tema claro/escuro/sistema
    // ------------------------------------------------------------------

    private int getThemeMode() {
        return getSharedPreferences(BlocklistStore.PREFS, MODE_PRIVATE)
                .getInt(KEY_THEME_MODE, THEME_SYSTEM);
    }

    private void applyThemeMode(int mode) {
        if (mode == THEME_DARK) {
            setTheme(R.style.Theme_HBlockAndroidDark);
        } else if (mode == THEME_LIGHT) {
            setTheme(R.style.Theme_HBlockAndroidLight);
        }
        // THEME_SYSTEM: não chama setTheme — vale o tema do manifesto,
        // cuja variante values-night segue o modo escuro do aparelho.
    }

    private void cycleThemeMode() {
        int next = (getThemeMode() + 1) % 3;
        getSharedPreferences(BlocklistStore.PREFS, MODE_PRIVATE)
                .edit().putInt(KEY_THEME_MODE, next).apply();
        recreate();
    }

    private static String themeModeLabel(int mode) {
        switch (mode) {
            case THEME_LIGHT:
                return "Claro";
            case THEME_DARK:
                return "Escuro";
            default:
                return "Sistema";
        }
    }

    // ------------------------------------------------------------------
    // Atualização do app (última release no GitHub)
    // ------------------------------------------------------------------

    private void checkForUpdate() {
        updateButton.setEnabled(false);
        progressBar.setVisibility(View.VISIBLE);
        final String current = currentVersionName();
        new Thread(() -> {
            String message;
            try {
                HttpURLConnection conn = (HttpURLConnection)
                        new URL(LATEST_RELEASE_API).openConnection();
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(15_000);
                conn.setRequestProperty("User-Agent", "hBlock-Android/" + current);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                int status = conn.getResponseCode();
                if (status != HttpURLConnection.HTTP_OK) {
                    throw new IllegalStateException(
                            "GitHub respondeu HTTP " + status);
                }
                String body;
                try (InputStream in = conn.getInputStream()) {
                    body = new String(readAll(in), StandardCharsets.UTF_8);
                } finally {
                    conn.disconnect();
                }
                JSONObject release = new JSONObject(body);
                final String tag = release.getString("tag_name");
                if (!VersionUtils.isNewer(tag, current)) {
                    message = "Você já está na versão mais recente (v"
                            + current + ").";
                    runOnUiThread(() -> {
                        updateButton.setEnabled(true);
                        progressBar.setVisibility(View.GONE);
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                    });
                    return;
                }
                String apkUrl = findApkUrl(release);
                runOnUiThread(() -> {
                    updateButton.setEnabled(true);
                    progressBar.setVisibility(View.GONE);
                    enqueueUpdateDownload(tag, apkUrl);
                });
            } catch (Exception e) {
                final String error = e.getMessage() != null
                        ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    updateButton.setEnabled(true);
                    progressBar.setVisibility(View.GONE);
                    Toast.makeText(this,
                            "Não foi possível verificar atualizações: "
                                    + error, Toast.LENGTH_LONG).show();
                });
            }
        }, "hblock-update-check").start();
    }

    /** URL do APK da release (prefere o asset do hblock), ou a página da release. */
    private static String findApkUrl(JSONObject release) throws Exception {
        JSONArray assets = release.optJSONArray("assets");
        String fallback = null;
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                String name = asset.optString("name", "");
                String url = asset.optString("browser_download_url", "");
                if (!url.isEmpty() && name.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                    if (name.toLowerCase(Locale.ROOT).contains("hblock")) {
                        return url;
                    }
                    if (fallback == null) {
                        fallback = url;
                    }
                }
            }
        }
        if (fallback != null) {
            return fallback;
        }
        return RELEASES_PAGE + release.getString("tag_name");
    }

    /**
     * Baixa o APK da nova versão com o DownloadManager do sistema (para
     * a pasta Downloads, com notificação — tocar nela abre o instalador;
     * assim não precisamos de provider próprio para compartilhar o arquivo).
     */
    private void enqueueUpdateDownload(String tag, String apkUrl) {
        String fileName = "hblock-android-" + tag + ".apk";
        try {
            DownloadManager dm = (DownloadManager)
                    getSystemService(DOWNLOAD_SERVICE);
            if (dm == null) {
                throw new IllegalStateException("DownloadManager indisponível");
            }
            DownloadManager.Request req = new DownloadManager.Request(
                    Uri.parse(apkUrl));
            req.setTitle("Atualização hBlock Android " + tag);
            req.setDescription(
                    "Quando terminar, toque na notificação para instalar.");
            req.setMimeType("application/vnd.android.package-archive");
            req.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName);
            dm.enqueue(req);
            Toast.makeText(this,
                    "Atualização " + tag + " baixando para Downloads. "
                            + "Toque na notificação quando terminar para instalar.",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            // Último recurso: abre a página da release no navegador.
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse(RELEASES_PAGE + tag)));
            } catch (Exception ignored) {
            }
            Toast.makeText(this,
                    "Baixe o APK manualmente na página da release " + tag + ".",
                    Toast.LENGTH_LONG).show();
        }
    }

    private String currentVersionName() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "1.0";
        }
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int read;
        while ((read = in.read(buf)) >= 0) {
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private void addAllowlist() {
        String domain = allowEdit.getText().toString().trim();
        if (domain.isEmpty()) {
            return;
        }
        try {
            // Escrita curta; faz fora da thread principal para não pesar.
            new Thread(() -> {
                Exception error = null;
                try {
                    BlocklistStore.addToAllowlist(this, domain);
                } catch (Exception e) {
                    error = e;
                }
                final Exception err = error;
                runOnUiThread(() -> {
                    if (err != null) {
                        Toast.makeText(this, err.getMessage(),
                                Toast.LENGTH_LONG).show();
                    } else {
                        allowEdit.setText("");
                        Toast.makeText(this,
                                "Domínio permitido (e subdomínios dele).",
                                Toast.LENGTH_SHORT).show();
                        refreshUi();
                    }
                });
            }).start();
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void clearAllowlist() {
        new Thread(() -> {
            try {
                BlocklistStore.clearAllowlist(this);
                runOnUiThread(() -> {
                    Toast.makeText(this, "Allowlist limpa.",
                            Toast.LENGTH_SHORT).show();
                    refreshUi();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == VPN_REQUEST) {
            if (resultCode == RESULT_OK) {
                startVpn();
            } else {
                Toast.makeText(this,
                        "Permissão da VPN negada — o bloqueio não foi ativado.",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void refreshUi() {
        boolean running = HBlockVpnService.running;

        statusText.setText(running
                ? "● Bloqueio ativo (VPN local)"
                : "○ Bloqueio parado");
        toggleButton.setText(running ? "Parar bloqueio" : "Ativar bloqueio");
        versionText.setText("Versão " + currentVersionName());
        themeButton.setText("Tema: " + themeModeLabel(getThemeMode())
                + " (toque para mudar)");

        int count = BlocklistStore.storedCount(this);
        long updated = BlocklistStore.lastUpdated(this);
        if (count == 0) {
            listInfoText.setText("Nenhuma lista baixada ainda.\n"
                    + DomainList.SOURCE_URL);
        } else {
            String when = updated > 0
                    ? new SimpleDateFormat("dd/MM/yyyy HH:mm",
                            new Locale("pt", "BR")).format(new Date(updated))
                    : "data desconhecida";
            listInfoText.setText("Lista hBlock: " + formatNumber(count)
                    + " domínios\nAtualizada em " + when
                    + " (" + BlocklistStore.getAllowlist().size()
                    + " na allowlist)");
        }

        statsText.setText("Consultas DNS: " + formatNumber(
                        (int) Math.min(Integer.MAX_VALUE,
                                HBlockVpnService.totalQueries))
                + "   •   Bloqueadas: " + formatNumber(
                        (int) Math.min(Integer.MAX_VALUE,
                                HBlockVpnService.blockedQueries)));
        lastBlockedText.setText(HBlockVpnService.lastBlockedDomain.isEmpty()
                ? "Último domínio bloqueado: —"
                : "Último domínio bloqueado: " + HBlockVpnService.lastBlockedDomain);

        if (running) {
            diagnosticText.setText("Upstream: "
                    + (HBlockVpnService.upstreamInUse.isEmpty()
                            ? "…" : HBlockVpnService.upstreamInUse)
                    + "\nÚltima consulta liberada: "
                    + HBlockVpnService.lastUpstreamStatus
                    + " (OK " + formatNumber((int) Math.min(Integer.MAX_VALUE,
                            HBlockVpnService.upstreamOk))
                    + " • falhas " + formatNumber(
                            (int) Math.min(Integer.MAX_VALUE,
                                    HBlockVpnService.upstreamFail)) + ")");
        } else {
            diagnosticText.setText(
                    "Ao ativar, o DNS da sua rede atual é usado primeiro "
                            + "para repassar os domínios liberados.");
        }

        if (!HBlockVpnService.lastError.isEmpty()) {
            errorText.setVisibility(View.VISIBLE);
            errorText.setText(HBlockVpnService.lastError);
        } else {
            errorText.setVisibility(View.GONE);
        }
    }

    private static boolean isIpv4(String s) {
        if (s == null) {
            return false;
        }
        String[] parts = s.trim().split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            int n;
            try {
                n = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return false;
            }
            if (n < 0 || n > 255) {
                return false;
            }
        }
        return true;
    }

    private static String formatNumber(int n) {
        return NumberFormat.getIntegerInstance(new Locale("pt", "BR")).format(n);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(pollRunnable);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(pollRunnable);
        super.onPause();
    }
}
