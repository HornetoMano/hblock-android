package br.felipe.hblock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
 *       Liberado → a consulta original é repassada ao DNS upstream, com o
 *       socket {@link #protect} para não entrar no próprio túnel, e a
 *       resposta volta para quem perguntou. Os candidatos a upstream
 *       (por ordem) são: os DNS da rede <b>original</b>, capturados antes
 *       de o túnel subir (roteador/ISP — caminho que a rede já prova que
 *       funciona), o DNS configurado na tela (padrão 1.1.1.1) e
 *       8.8.8.8. A consulta vai <b>em paralelo</b> para todos via UDP/53
 *       e o primeiro que responder vence; se o UDP falhar (rede que
 *       bloqueia/sequestra DNS público), tenta TCP/53.</li>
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
    private static final int UPSTREAM_TIMEOUT_MS = 2_800;
    private static final int UPSTREAM_TCP_TIMEOUT_MS = 2_500;
    // Rede que sequestra/bloqueia DNS público é comum: mais candidatos
    // simultâneos que isso só pesam no roteador.
    private static final int MAX_UPSTREAM_CANDIDATES = 4;

    /** Extra (String[]) com os DNS da rede original, capturados pela Activity antes de subir a VPN. */
    public static final String EXTRA_UNDERLYING_DNS = "underlying_dns";

    public static volatile boolean running = false;
    /** {@code true} entre o START e o túnel ficar de pé (a tela mostra "Ativando…"). */
    public static volatile boolean startingUp = false;
    public static volatile long totalQueries = 0;
    public static volatile long blockedQueries = 0;
    public static volatile String lastBlockedDomain = "";
    public static volatile String lastError = "";
    /** Etapa atual/última da ativação (diagnóstico, persistido). */
    public static volatile String startStage = "";
    /** Diagnóstico do upstream em uso (mostrado na tela). */
    public static volatile String upstreamInUse = "";
    public static volatile String lastUpstreamStatus = "—";
    public static volatile long upstreamOk = 0;
    public static volatile long upstreamFail = 0;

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
    /** Candidatos a upstream desta subida, já deduplicados (DNS original primeiro). */
    private volatile List<String> upstreamCandidates = Collections.emptyList();
    private volatile List<String> underlyingFromActivity = null;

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
        if (intent != null) {
            String[] extra = intent.getStringArrayExtra(EXTRA_UNDERLYING_DNS);
            underlyingFromActivity = extra == null
                    ? null : new ArrayList<>(java.util.Arrays.asList(extra));
        }
        setStartStage("serviço iniciado");
        setLastError("");
        stopping = false;
        starting = true;
        startingUp = true;
        final int generation = ++startGeneration;
        // Serviço iniciado via startForegroundService precisa chamar
        // startForeground() logo no começo (prazo ~5s no Android 12+).
        // Se isso falhar, a ativacao continua mesmo assim (ver metodo).
        try {
            startForegroundCompat();
        } catch (Throwable e) {
            setLastError("Aviso da VPN falhou (" + e.getMessage()
                    + "), mas o bloqueio continua subindo.");
        }
        startAsync(generation);
        return START_STICKY;
    }

    /**
     * Registra um erro de ativação no campo estático (lido pela tela no
     * mesmo processo) e também em disco — se o processo morrer junto,
     * a tela ainda mostra o que houve em vez de um "não ativa" mudo.
     */
    private void setLastError(String error) {
        String composed = error == null ? "" : error;
        if (!composed.isEmpty() && !startStage.isEmpty()) {
            composed += " [etapa: " + startStage + "]";
        }
        lastError = composed;
        try {
            BlocklistStore.saveLastError(this, lastError);
        } catch (Exception ignored) {
        }
    }

    private void setStartStage(String stage) {
        startStage = stage == null ? "" : stage;
        try {
            BlocklistStore.saveLastStage(this, startStage);
        } catch (Exception ignored) {
        }
    }

    private void startAsync(final int generation) {
        Thread t = new Thread(() -> {
            try {
                upstreamPrimary = BlocklistStore.upstreamDns(this);
                if (upstreamPrimary.equals(BlocklistStore.FALLBACK_UPSTREAM)) {
                    upstreamFallback = BlocklistStore.DEFAULT_UPSTREAM;
                }
                // ANTES de establish(): neste momento a rede ativa ainda é
                // a underlying, então dá para saber quais são os DNS dela
                // (roteador/ISP). É o caminho de repasse mais confiável —
                // redes que bloqueiam/sequestram DNS público (1.1.1.1,
                // 8.8.8.8) são o motivo nº 1 de "ativou e nada conecta".
                List<String> underlying = underlyingFromActivity != null
                        && !underlyingFromActivity.isEmpty()
                        ? underlyingFromActivity
                        : captureUnderlyingDns(this);
                upstreamCandidates = buildCandidates(underlying);
                upstreamInUse = join(upstreamCandidates);
                setStartStage("carregando a lista do hBlock");
                int loaded = BlocklistStore.ensureLoaded(this);
                if (generation != startGeneration) {
                    return; // um STOP chegou durante a carga: desiste
                }
                if (loaded == 0) {
                    setLastError("Nenhuma lista do hBlock baixada. "
                            + "Baixe a lista no app e tente de novo.");
                    stopSelf();
                    return;
                }
                setStartStage("lista carregada (" + loaded
                        + " domínios), abrindo o túnel VPN");
                if (!establishTunnel()) {
                    setLastError("Não foi possível abrir o túnel VPN "
                            + "(permissão da VPN revogada? toque em Ativar de novo "
                            + "e aceite o diálogo do sistema).");
                    stopSelf();
                    return;
                }
                if (generation != startGeneration) {
                    stopTunnelQuietly();
                    return;
                }
                totalQueries = 0;
                blockedQueries = 0;
                upstreamOk = 0;
                upstreamFail = 0;
                lastUpstreamStatus = "—";
                lastBlockedDomain = "";
                setStartStage("túnel aberto, aguardando o primeiro pacote");
                workers = Executors.newCachedThreadPool();
                running = true;
                loopThread = new Thread(this::packetLoop, "hblock-tun");
                loopThread.start();
            } catch (Throwable e) {
                // Throwable (inclui OutOfMemoryError ao carregar a lista):
                // qualquer falha aqui tem que aparecer na tela e liberar o
                // estado — senão o serviço fica "starting" para sempre e
                // nenhum toque subsequente em Ativar faz efeito.
                if (generation == startGeneration) {
                    setLastError("Falha ao iniciar: " + e.getMessage());
                    stopTunnelQuietly();
                    stopSelf();
                }
            } finally {
                if (generation == startGeneration) {
                    starting = false;
                    startingUp = false;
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
        // CRITICO: por padrao o fd do establish() e NAO-bloqueante
        // (documentacao do AOSP), e um read() sem pacote pronto retorna 0
        // na hora — nosso loop interpretava isso como "tunel acabou" e
        // derrubava a ativacao. Era esse o bug do "Ativando -> parado".
        builder.setBlocking(true);
        // O próprio app fica fora do túnel: baixar a lista e repassar
        // consultas ao upstream não podem entrar em loop nem ser bloqueados.
        builder.addDisallowedApplication(getPackageName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                builder.setMetered(false);
            } catch (Exception ignored) {
                // Opcional: algumas ROMs rejeitam; nao impede a VPN.
            }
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
        FileInputStream in = null;
        boolean readAnyPacket = false;
        try {
            // Dentro do try: se abrir o stream de leitura falhar, isso
            // tambem vira erro visivel (antes a thread morria em silencio
            // com o tunel aberto e o status preso em "ativo"/"parado").
            in = new FileInputStream(tunFd.getFileDescriptor());
            byte[] buffer = new byte[32767];
            while (!stopping) {
                int len = in.read(buffer);
                if (len == 0) {
                    // Nenhum pacote pronto ainda (fd nao-bloqueante em
                    // alguma ROM, ou retorno vazio do TUN): NAO e fim do
                    // tunel. Continua lendo, com uma pausa curta para nao
                    // girar a CPU nesse caso. O fim real e len < 0.
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    continue;
                }
                if (len < 0) {
                    if (!stopping) {
                        setLastError("A leitura do túnel terminou (retorno "
                                + len + "). Feche e abra o app, desligue "
                                + "outras VPNs e toque em Ativar de novo; "
                                + "se repetir, copie este texto.");
                    }
                    break;
                }
                if (!readAnyPacket) {
                    readAnyPacket = true;
                    setStartStage("túnel lendo pacotes");
                }
                try {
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
                } catch (Exception e) {
                    // Um pacote estranho nunca pode matar o loop: túnel vivo
                    // com loop morto = DNS do sistema apontando para um IP
                    // que ninguém responde ("nada conecta").
                    if (!stopping) {
                        lastError = "Erro ao processar pacote: " + e.getMessage();
                    }
                }
            }
        } catch (Throwable e) {
            if (!stopping) {
                setLastError("Túnel encerrado: " + e);
            }
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (!stopping) {
                // Saída inesperada do loop: derruba o túnel (o Android tira
                // 10.10.10.2 do DNS do sistema e a internet volta ao normal)
                // em vez de deixar um DNS morto configurado. E garante um
                // erro visivel mesmo em caminhos que nao lancaram excecao.
                if (lastError.isEmpty()) {
                    setLastError("O túnel foi encerrado inesperadamente "
                            + "durante a ativação. Toque em Ativar de novo; "
                            + "se repetir, copie este texto.");
                }
                stopTunnelQuietly();
                stopSelf();
            }
        }
    }

    private void handleDns(IpPacket.UdpPacket request, byte[] payload) {
        DnsPacket.Question question = null;
        try {
            question = DnsPacket.parseQuestion(payload);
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
        } catch (Exception e) {
            if (!stopping) {
                lastError = "Erro interno no DNS: " + e.getMessage();
            }
            if (question != null) {
                try {
                    byte[] packet = IpPacket.buildUdpResponse(request,
                            DnsPacket.buildServFailResponse(payload, question));
                    synchronized (writeLock) {
                        if (tunOut != null && !stopping) {
                            tunOut.write(packet);
                            tunOut.flush();
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Monta a lista de candidatos a upstream desta subida: DNS da rede
     * original primeiro, depois o configurado na tela e os públicos.
     * Filtra o nosso DNS virtual (loop) e limita o total.
     */
    private List<String> buildCandidates(List<String> underlying) {
        Set<String> set = new LinkedHashSet<>();
        if (underlying != null) {
            for (String ip : underlying) {
                addCandidate(set, ip);
            }
        }
        addCandidate(set, upstreamPrimary);
        addCandidate(set, upstreamFallback);
        addCandidate(set, BlocklistStore.DEFAULT_UPSTREAM);
        addCandidate(set, BlocklistStore.FALLBACK_UPSTREAM);
        List<String> out = new ArrayList<>(set);
        while (out.size() > MAX_UPSTREAM_CANDIDATES) {
            out.remove(out.size() - 1);
        }
        return Collections.unmodifiableList(out);
    }

    private static void addCandidate(Set<String> set, String ip) {
        if (ip == null) {
            return;
        }
        String v = ip.trim();
        if (v.isEmpty() || v.equals(VIRTUAL_DNS) || v.equals("127.0.0.1")
                || v.equals("::1")) {
            return;
        }
        set.add(v);
    }

    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(s);
        }
        return sb.toString();
    }

    /** IP/domínio de teste do botão "Testar conectividade do DNS". */
    public static final String PROBE_DOMAIN = "example.com";

    /**
     * Envia uma consulta DNS real para {@code server} e devolve o resultado:
     * "OK" (respondeu), "timeout" ou "falhou (<mensagem>)".
     */
    public static String probeDns(String server, int timeoutMs) {
        if (server == null || server.trim().isEmpty()) {
            return "nenhum servidor configurado";
        }
        byte[] query = DnsPacket.buildQuery(0x1234, PROBE_DOMAIN,
                DnsPacket.TYPE_A);
        try {
            DatagramSocket socket = new DatagramSocket();
            try {
                socket.setSoTimeout(timeoutMs);
                socket.connect(InetAddress.getByName(server), 53);
                socket.send(new DatagramPacket(query, query.length));
                byte[] buf = new byte[512];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(resp);
                } catch (java.net.SocketTimeoutException e) {
                    return "timeout (" + timeoutMs + " ms)";
                }
                return "OK (resposta " + resp.getLength() + " bytes)";
            } finally {
                socket.close();
            }
        } catch (Exception e) {
            return "falhou: " + e.getMessage();
        }
    }

    /**
     * Lê os servidores DNS da rede ativa <b>atual</b>. Deve ser chamado
     * quando a nossa VPN ainda não está no ar (senão o DNS ativo é o
     * nosso 10.10.10.2 — filtrado fora aqui). API 23+.
     */
    public static List<String> captureUnderlyingDns(Context ctx) {
        List<String> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return out;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return out;
            }
            Network network = cm.getActiveNetwork();
            if (network == null) {
                return out;
            }
            LinkProperties lp = cm.getLinkProperties(network);
            if (lp == null) {
                return out;
            }
            for (InetAddress addr : lp.getDnsServers()) {
                String host = addr.getHostAddress();
                if (host != null && !host.equals(VIRTUAL_DNS)) {
                    out.add(host);
                }
            }
        } catch (Exception ignored) {
            // Sem captura: os candidatos públicos assumem.
        }
        return out;
    }

    /**
     * Repassa a consulta aos candidatos a upstream <b>em paralelo</b>
     * (UDP/53) e devolve a primeira resposta; se o UDP falhar em todos,
     * tenta TCP/53 em sequência. {@code null} só se ninguém responder.
     *
     * <p>Paralelo importa: antes era um servidor por vez com 3 s de
     * timeout — numa rede que ignora 1.1.1.1/8.8.8.8 a consulta só
     * falhava depois de 6 s, quando o resolver do sistema já tinha
     * desistido ("nada conecta").</p>
     */
    private byte[] forwardUpstream(byte[] query) {
        List<String> servers = upstreamCandidates;
        if (servers == null || servers.isEmpty()) {
            servers = buildCandidates(null);
            upstreamCandidates = servers;
            upstreamInUse = join(servers);
        }

        final byte[][] result = new byte[1][];
        final String[] winner = new String[1];
        final long[] winnerMs = new long[1];
        final CountDownLatch latch = new CountDownLatch(1);
        final List<DatagramSocket> openSockets =
                Collections.synchronizedList(new ArrayList<DatagramSocket>());

        for (final String server : servers) {
            Thread t = new Thread(() -> {
                long start = System.nanoTime();
                byte[] resp = queryUdp(server, query, openSockets);
                if (resp != null) {
                    long ms = (System.nanoTime() - start) / 1_000_000L;
                    synchronized (result) {
                        if (result[0] == null) {
                            result[0] = resp;
                            winner[0] = server;
                            winnerMs[0] = ms;
                            latch.countDown();
                        }
                    }
                }
            }, "hblock-upstream");
            t.setDaemon(true);
            t.start();
        }

        try {
            latch.await(UPSTREAM_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // Fecha os sockets perdedores (acorda quem está em receive()).
        synchronized (openSockets) {
            for (DatagramSocket s : openSockets) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        }

        synchronized (result) {
            if (result[0] != null) {
                upstreamOk++;
                lastUpstreamStatus = "OK via " + winner[0]
                        + " (" + winnerMs[0] + " ms)";
                return result[0];
            }
        }

        // UDP morreu em todos: TCP/53 costuma passar onde o UDP é
        // bloqueado/sequestrado (e é o fallback natural do DNS).
        for (String server : servers) {
            long start = System.nanoTime();
            byte[] resp = queryTcp(server, query);
            if (resp != null) {
                long ms = (System.nanoTime() - start) / 1_000_000L;
                upstreamOk++;
                lastUpstreamStatus = "OK via " + server + " TCP (" + ms + " ms)";
                return resp;
            }
        }

        upstreamFail++;
        lastUpstreamStatus = "falhou em todos (" + join(servers) + ")";
        return null;
    }

    private byte[] queryUdp(String server, byte[] query,
                            List<DatagramSocket> openSockets) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            openSockets.add(socket);
            // Sem protect() o pacote entraria no nosso próprio túnel.
            if (!protect(socket)) {
                return null;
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
            return null; // timeout/rede: outro candidato pode vencer
        } finally {
            if (socket != null) {
                socket.close();
            }
        }
    }

    /** Consulta DNS via TCP/53 (comprimento de 2 bytes + mensagem, RFC 1035 §4.2.2). */
    private byte[] queryTcp(String server, byte[] query) {
        Socket socket = null;
        try {
            socket = new Socket();
            if (!protect(socket)) {
                return null;
            }
            socket.connect(new InetSocketAddress(server, 53),
                    UPSTREAM_TCP_TIMEOUT_MS);
            socket.setSoTimeout(UPSTREAM_TCP_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write((query.length >> 8) & 0xFF);
            out.write(query.length & 0xFF);
            out.write(query);
            out.flush();
            InputStream in = socket.getInputStream();
            byte[] lenBuf = readExactly(in, 2);
            if (lenBuf == null) {
                return null;
            }
            int len = ((lenBuf[0] & 0xFF) << 8) | (lenBuf[1] & 0xFF);
            if (len <= 0 || len > 65535) {
                return null;
            }
            return readExactly(in, len);
        } catch (Exception e) {
            return null;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static byte[] readExactly(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int read = in.read(buf, off, len - off);
            if (read < 0) {
                return null;
            }
            off += read;
        }
        return buf;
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
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            // ROMs diferentes rejeitam o type specialUse/NONE de formas
            // diferentes. Uma falha aqui não pode derrubar a ativacao:
            // tenta o overload simples e, se tambem falhar, segue sem
            // notificacao (a VPN ainda sobe; so perdemos o aviso).
            try {
                startForeground(NOTIFICATION_ID, notification);
            } catch (Exception ignored) {
                setLastError("Aviso da VPN falhou (" + e.getMessage()
                        + "), mas o bloqueio continua subindo.");
            }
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
        startingUp = false;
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
        // O sistema revogando a VPN (outra VPN assumiu, revogacao manual,
        // politica do aparelho) era um caminho silencioso para "parado".
        if (!stopping) {
            setLastError("A VPN foi revogada pelo sistema (outra VPN ativa "
                    + "ou revogação nas configurações). Desligue as outras "
                    + "VPNs e toque em Ativar de novo.");
        }
        stopTunnel();
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        // Encerramento pelo sistema no meio da ativacao, sem ter passado
        // por stopTunnel(): registra o motivo em vez de sumir em silencio.
        // Paradas intencionais passam por stopTunnel() antes (stopping=true).
        if (!stopping && (running || startingUp) && lastError.isEmpty()) {
            setLastError("O serviço de VPN foi encerrado pelo sistema "
                    + "durante a ativação. Toque em Ativar de novo; se "
                    + "repetir, copie este texto (e confira o botão de "
                    + "bateria em segundo plano).");
        }
        stopTunnel();
        super.onDestroy();
    }
}
