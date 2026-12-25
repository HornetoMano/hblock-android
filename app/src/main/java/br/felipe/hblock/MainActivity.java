package br.felipe.hblock;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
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

    private TextView statusText;
    private TextView listInfoText;
    private TextView statsText;
    private TextView lastBlockedText;
    private TextView errorText;
    private ProgressBar progressBar;
    private Button downloadButton;
    private Button toggleButton;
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
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        listInfoText = findViewById(R.id.listInfoText);
        statsText = findViewById(R.id.statsText);
        lastBlockedText = findViewById(R.id.lastBlockedText);
        errorText = findViewById(R.id.errorText);
        progressBar = findViewById(R.id.progressBar);
        downloadButton = findViewById(R.id.downloadButton);
        toggleButton = findViewById(R.id.toggleButton);
        upstreamEdit = findViewById(R.id.upstreamEdit);
        allowEdit = findViewById(R.id.allowEdit);
        Button allowButton = findViewById(R.id.allowButton);
        Button clearAllowButton = findViewById(R.id.clearAllowButton);

        upstreamEdit.setText(BlocklistStore.upstreamDns(this));

        downloadButton.setOnClickListener(v -> startDownload());
        toggleButton.setOnClickListener(v -> toggleVpn());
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
