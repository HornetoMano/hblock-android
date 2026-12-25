package br.felipe.hblock;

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
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;

import com.google.android.material.color.DynamicColors;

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
 * <p>Interface Material Design 3 (AppCompat + Material Components),
 * incluindo cores dinâmicas do sistema (Material You) quando disponíveis.
 */
public class MainActivity extends AppCompatActivity {

    private static final int VPN_REQUEST = 1;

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
    private Button batteryButton;
    private Button testDnsButton;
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
        // Material You: cores dinamicas do aparelho (Android 12+), se houver.
        // O modo claro/escuro ja foi aplicado pelo HBlockApplication.
        DynamicColors.applyToActivityIfAvailable(this);
        setContentView(R.layout.activity_main);

        // Se um erro de ativacao derrubou o processo na sessao anterior,
        // recupera o texto salvo para a tela mostrar o que aconteceu.
        if (HBlockVpnService.lastError.isEmpty()) {
            HBlockVpnService.lastError =
                    BlocklistStore.savedLastError(this);
        }
        if (HBlockVpnService.startStage.isEmpty()) {
            HBlockVpnService.startStage =
                    BlocklistStore.savedLastStage(this);
        }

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
        batteryButton = findViewById(R.id.batteryButton);
        testDnsButton = findViewById(R.id.testDnsButton);
        upstreamEdit = findViewById(R.id.upstreamEdit);
        allowEdit = findViewById(R.id.allowEdit);
        Button allowButton = findViewById(R.id.allowButton);
        Button clearAllowButton = findViewById(R.id.clearAllowButton);

        upstreamEdit.setText(BlocklistStore.upstreamDns(this));

        downloadButton.setOnClickListener(v -> startDownload());
        toggleButton.setOnClickListener(v -> toggleVpn());
        updateButton.setOnClickListener(v -> checkForUpdate());
        themeButton.setOnClickListener(v -> cycleThemeMode());
        batteryButton.setOnClickListener(v -> openBatterySettings());
        testDnsButton.setOnClickListener(v -> testDns());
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
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (Exception e) {
            // Ex.: restricao de background de alguma ROM. Mostra o motivo
            // em vez de um "toquei e nada aconteceu".
            String message = "Não foi possível iniciar o bloqueio: "
                    + e.getMessage();
            HBlockVpnService.lastError = message;
            BlocklistStore.saveLastError(this, message);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            refreshUi();
            return;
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

    private void cycleThemeMode() {
        int next = (BlocklistStore.themeMode(this) + 1) % 3;
        BlocklistStore.setThemeMode(this, next);
        // O AppCompatDelegate recria a Activity com o novo modo noturno.
        AppCompatDelegate.setDefaultNightMode(
                BlocklistStore.nightModeFor(next));
    }

    private static String themeModeLabel(int mode) {
        switch (mode) {
            case BlocklistStore.THEME_LIGHT:
                return "Claro";
            case BlocklistStore.THEME_DARK:
                return "Escuro";
            default:
                return "Sistema";
        }
    }

    /** Testa um DNS real: envia uma consulta para o primeiro upstream. */
    private void testDns() {
        String server;
        if (HBlockVpnService.upstreamInUse != null
                && !HBlockVpnService.upstreamInUse.isEmpty()) {
            String[] cands = HBlockVpnService.upstreamInUse
                    .split(",\\s*");
            server = cands.length > 0 ? cands[0] : null;
        } else {
            server = upstreamEdit.getText().toString().trim();
        }
        if (server == null || server.isEmpty()) {
            server = BlocklistStore.DEFAULT_UPSTREAM;
        }
        diagnosticText.setText("Testando DNS " + server + " com consulta para "
                + HBlockVpnService.PROBE_DOMAIN + "…");
        Toast.makeText(this, "Enviando consulta DNS para " + server,
                Toast.LENGTH_SHORT).show();
        final String srv = server;
        new Thread(() -> {
            final String result = HBlockVpnService.probeDns(srv, 2500);
            runOnUiThread(() -> {
                diagnosticText.setText("Teste de DNS para " + srv + ": "
                        + result);
            });
        }).start();
    }

    /**
     * Abre o diálogo do sistema para tirar o app da otimização de
     * bateria — em várias ROMs (Xiaomi, Samsung etc.) é isso que mata o
     * serviço da VPN em segundo plano e o bloqueio "não ativa"/cai sozinho.
     */
    private void openBatterySettings() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Toast.makeText(this,
                        "Abra Ajustes → Apps → hBlock Android → Bateria "
                                + "e escolha 'Sem restrições'.",
                        Toast.LENGTH_LONG).show();
            }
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

        boolean startingUp = HBlockVpnService.startingUp && !running;
        statusText.setText(running
                ? "● Bloqueio ativo (VPN local)"
                : startingUp
                        ? "◌ Ativando… (carregando a lista)"
                        : "○ Bloqueio parado");
        toggleButton.setText(running
                ? "Parar bloqueio"
                : startingUp ? "Ativando…" : "Ativar bloqueio");
        toggleButton.setEnabled(!startingUp);
        versionText.setText("Versão " + currentVersionName());
        themeButton.setText("Tema: "
                + themeModeLabel(BlocklistStore.themeMode(this))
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

        if (running || startingUp) {
            String status = HBlockVpnService.lastUpstreamStatus;
            diagnosticText.setText("Upstream: "
                    + (HBlockVpnService.upstreamInUse.isEmpty()
                            ? "…" : HBlockVpnService.upstreamInUse)
                    + "\nÚltima consulta liberada: "
                    + (status.isEmpty()
                            ? "—" : status)
                    + " (OK " + formatNumber((int) Math.min(Integer.MAX_VALUE,
                            HBlockVpnService.upstreamOk))
                    + " • falhas " + formatNumber(
                            (int) Math.min(Integer.MAX_VALUE,
                                    HBlockVpnService.upstreamFail)) + ")");
            if (HBlockVpnService.upstreamFail > 0
                    && HBlockVpnService.upstreamOk == 0
                    && status.contains("falhou em todos")) {
                diagnosticText.append("\nAviso: nenhum DNS respondeu para "
                        + "consultas de domínios liberados. Verifique: (1) "
                        + "conexão com a internet; (2) o DNS privado do "
                        + "Android desligado; (3) outros apps com resolvedor "
                        + "próprio contornam esse filtro.");
            }
        } else {
            String stage = HBlockVpnService.startStage;
            diagnosticText.setText(stage.isEmpty()
                    ? "Ao ativar, o DNS da sua rede atual é usado primeiro "
                            + "para repassar os domínios liberados."
                    : "Último registro da ativação: etapa \"" + stage + "\". "
                            + "Se aparecer parado sem erro acima, copie "
                            + "este texto ao reportar o problema.");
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
