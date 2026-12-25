package br.felipe.hblock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serviço de VPN local (sem servidor, sem root) que funciona como um
 * filtro DNS com a lista do hBlock.
 *
 * <p>Como funciona:
 * <ol>
 *   <li>O túnel anuncia {@code 10.10.10.2} como servidor DNS do sistema e
 *       captura <b>apenas</b> o tráfego destinado a esse IP (rota /32).
 *       Todo o resto (sites, apps, IPv6...) segue o caminho normal — é a
 *       técnica usada por bloqueadores DNS leves como o DNS66.</li>
 *   <li>Consultas DNS que chegam ao túnel são extraídas dos pacotes IP,
 *       o QNAME é comparado com a lista do hBlock (busca binária, com
 *       herança para subdomínios, respeitando a allowlist).</li>
 *   <li>Bloqueado → resposta sintética local (0.0.0.0 / :: / NODATA).
 *       Liberado → a consulta original é repassada via UDP/53 para o DNS
 *       upstream configurado (padrão 1.1.1.1, reserva 8.8.8.8), com o
 *       socket {@link #protect} para não entrar no próprio túnel, e a
 *       resposta volta para quem perguntou.</li>
 * </ol>
 *
 * <p>Limitações conhecidas (inerentes ao método, ver README):
 * DNS-over-HTTPS (porta 443), DNS-over-TLS/853 do "DNS privado" do
 * Android e resolvedores hardcoded embutidos em apps não passam por aqui.
 *
 * <p>Estatísticas (consultas/bloqueios/último bloqueado) ficam em campos
 * static voláteis: a Activity lê no mesmo processo, sem IPC.
 */
public class HBlockVpnService extends VpnService {

    public static final String ACTION_START = "br.felipe.hblock.START";
    public static final String ACTION_STOP = "br.felipe.hblock.STOP";

    // IP virtual do nosso servidor DNS dentro do túnel.
    static final String VIRTUAL_DNS = "10.10.10.2";

    private static final int NOTIFICATION_ID = 1001;
    private static final int UPSTREAM_TIMEOUT_MS = 3_000;

    public static volatile boolean running = false;
    public static volatile long totalQueries = 0;
    public static volatile long blockedQueries = 0;
    public static volatile String lastBlockedDomain = "";
    public static volatile String lastError = "";

    private final Object writeLock = new Object();
    private volatile boolean stopping = false;
    // Geração da inicialização: um STOP que chega enquanto a thread de
    // start ainda está carregando a lista invalida aquela tentativa, para
    // ela não abrir um túnel "zumbi" depois que o serviço parou.
    private volatile int startGeneration = 0;
    private volatile boolean starting = false;

    private ParcelFileDescriptor tunFd;
    private FileOutputStream tunOut;
    private Thread loopThread;
    private ExecutorService workers;
    private String upstreamPrimary = BlocklistStore.DEFAULT_UPSTREAM;
    private String upstreamFallback = BlocklistStore.FALLBACK_UPSTREAM;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            startGeneration++; // invalida qualquer start ainda em andamento
            stopTunnel();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running || starting) {
            return START_STICKY;
        }
        lastError = "";
        stopping = false;
        starting = true;
        final int generation = ++startGeneration;
        // Serviço iniciado via startForegroundService precisa chamar
        // startForeground() logo no começo (prazo ~5s no Android 12+).
        startForegroundCompat();
        startAsync(generation);
        return START_STICKY;
    }

    private void startAsync(final int generation) {
        Thread t = new Thread(() -> {
            try {
                upstreamPrimary = BlocklistStore.upstreamDns(this);
                if (upstreamPrimary.equals(BlocklistStore.FALLBACK_UPSTREAM)) {
                    upstreamFallback = BlocklistStore.DEFAULT_UPSTREAM;
                }
                int loaded = BlocklistStore.ensureLoaded(this);
                if (generation != startGeneration) {
                    return; // um STOP chegou durante a carga: desiste
                }
                if (loaded == 0) {
                    lastError = "Nenhuma lista do hBlock baixada. "
                            + "Baixe a lista no app e tente de novo.";
                    stopSelf();
                    return;
                }
                if (!establishTunnel()) {
                    lastError = "Não foi possível abrir o túnel VPN.";
                    stopSelf();
                    return;
                }
                if (generation != startGeneration) {
                    stopTunnelQuietly();
                    return;
                }
                totalQueries = 0;
                blockedQueries = 0;
                lastBlockedDomain = "";
                workers = Executors.newCachedThreadPool();
                running = true;
                loopThread = new Thread(this::packetLoop, "hblock-tun");
                loopThread.start();
            } catch (Exception e) {
                if (generation == startGeneration) {
                    lastError = "Falha ao iniciar: " + e.getMessage();
                    stopTunnelQuietly();
                    stopSelf();
                }
            } finally {
                if (generation == startGeneration) {
                    starting = false;
                }
            }
        }, "hblock-start");
        t.setDaemon(true);
        t.start();
    }

    private boolean establishTunnel() throws PackageManager.NameNotFoundException {
        Builder builder = new Builder();
        builder.setSession("hBlock");
        builder.setMtu(1500);
        builder.addAddress(VIRTUAL_DNS, 32);
        builder.addRoute(VIRTUAL_DNS, 32);
        builder.addDnsServer(VIRTUAL_DNS);
        // O próprio app fica fora do túnel: baixar a lista e repassar
        // consultas ao upstream não podem entrar em loop nem ser bloqueados.
        builder.addDisallowedApplication(getPackageName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false);
        }
        tunFd = builder.establish();
        if (tunFd == null) {
            return false;
        }
        tunOut = new FileOutputStream(tunFd.getFileDescriptor());
        return true;
    }

    /** Loop principal: lê pacotes IP do túnel e despacha os DNS. */
    private void packetLoop() {
        FileInputStream in = new FileInputStream(tunFd.getFileDescriptor());
        byte[] buffer = new byte[32767];
        try {
            while (!stopping) {
                int len = in.read(buffer);
                if (len <= 0) {
                    break;
                }
                IpPacket.UdpPacket packet = IpPacket.parseUdp(buffer, len);
                if (!IpPacket.isDns(packet)) {
                    continue;
                }
                final IpPacket.UdpPacket req = packet;
                final byte[] payload = packet.payload;
                ExecutorService w = workers;
                if (w != null && !w.isShutdown()) {
                    w.execute(() -> handleDns(req, payload));
                }
            }
        } catch (IOException e) {
            if (!stopping) {
                lastError = "Túnel encerrado: " + e.getMessage();
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handleDns(IpPacket.UdpPacket request, byte[] payload) {
        DnsPacket.Question question = DnsPacket.parseQuestion(payload);
        if (question == null) {
            return; // consulta malformada ou resposta: descarta
        }
        totalQueries++;

        byte[] answer;
        if (BlocklistStore.isBlocked(question.name)) {
            blockedQueries++;
            lastBlockedDomain = question.name;
            answer = DnsPacket.buildBlockedResponse(payload, question);
        } else {
            answer = forwardUpstream(payload);
            if (answer == null) {
                answer = DnsPacket.buildServFailResponse(payload, question);
            }
        }

        byte[] responsePacket = IpPacket.buildUdpResponse(request, answer);
        synchronized (writeLock) {
            if (tunOut != null && !stopping) {
                try {
                    tunOut.write(responsePacket);
                    tunOut.flush();
                } catch (IOException ignored) {
                    // Túnel fechando: a consulta se perde e o cliente repete.
                }
            }
        }
    }

    /**
     * Repassa a consulta ao DNS upstream (com fallback) e devolve a
     * resposta bruta, ou {@code null} se ninguém respondeu.
     */
    private byte[] forwardUpstream(byte[] query) {
        String[] servers = upstreamPrimary.equals(upstreamFallback)
                ? new String[]{upstreamPrimary}
                : new String[]{upstreamPrimary, upstreamFallback};
        for (String server : servers) {
            DatagramSocket socket = null;
            try {
                socket = new DatagramSocket();
                // Sem protect() o pacote entraria no nosso próprio túnel.
                if (!protect(socket)) {
                    continue;
                }
                socket.setSoTimeout(UPSTREAM_TIMEOUT_MS);
                socket.connect(InetAddress.getByName(server), 53);
                socket.send(new DatagramPacket(query, query.length));
                byte[] buf = new byte[8192];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                socket.receive(resp);
                byte[] out = new byte[resp.getLength()];
                System.arraycopy(resp.getData(), 0, out, 0, resp.getLength());
                return out;
            } catch (Exception e) {
                // Timeout/erro de rede: tenta o próximo servidor.
            } finally {
                if (socket != null) {
                    socket.close();
                }
            }
        }
        return null;
    }

    private void startForegroundCompat() {
        NotificationManager nm =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    "hblock_vpn", "Bloqueio hBlock ativo",
                    NotificationManager.IMPORTANCE_LOW);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
            builder = new Notification.Builder(this, "hblock_vpn");
        } else {
            builder = new Notification.Builder(this);
        }
        Intent openApp = new Intent(this, MainActivity.class);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, openApp, piFlags);
        Notification notification = builder
                .setContentTitle("hBlock Android")
                .setContentText("Bloqueando anúncios e rastreadores via DNS")
                .setSmallIcon(R.drawable.ic_stat_hblock)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void stopTunnelQuietly() {
        try {
            stopTunnel();
        } catch (Exception ignored) {
        }
    }

    private synchronized void stopTunnel() {
        stopping = true;
        running = false;
        starting = false;
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        if (tunOut != null) {
            try {
                tunOut.close();
            } catch (IOException ignored) {
            }
            tunOut = null;
        }
        if (tunFd != null) {
            try {
                tunFd.close();
            } catch (IOException ignored) {
            }
            tunFd = null;
        }
        loopThread = null;
    }

    @Override
    public void onRevoke() {
        stopTunnel();
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        stopTunnel();
        super.onDestroy();
    }
}
