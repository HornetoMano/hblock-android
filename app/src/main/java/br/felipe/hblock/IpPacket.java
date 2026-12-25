package br.felipe.hblock;

/**
 * Leitura/escrita mínima de pacotes IP+UDP do túnel da VpnService.
 *
 * <p>Só interessa UDP com destino porta 53 (DNS): todo o resto que entrar
 * no túnel é descartado pelo chamador. Neste app o túnel só captura o
 * tráfego destinado ao IP virtual do nosso DNS (ver HBlockVpnService),
 * então na prática só chega DNS.
 *
 * <p>As respostas montadas aqui trocam origem/destino e recalculam os
 * checksums. No IPv6 o checksum UDP é obrigatório — por isso ele é
 * calculado de verdade nos dois casos (pseudo-cabeçalho incluso).
 *
 * <p>Puro (sem Android), para poder ser testado na JVM.
 */
public final class IpPacket {

    public static final int DNS_PORT = 53;
    private static final int PROTO_UDP = 17;

    private IpPacket() {
    }

    /** Um datagrama UDP extraído de um pacote IP. */
    public static final class UdpPacket {
        public boolean ipv6;
        public byte[] srcIp;
        public byte[] dstIp;
        public int srcPort;
        public int dstPort;
        public byte[] payload;
    }

    /**
     * Extrai o datagrama UDP de um pacote IP (v4 ou v6 sem cabeçalhos de
     * extensão). {@code length} é quantos bytes do buffer são válidos
     * (o resto do buffer do TUN pode ter lixo da leitura anterior).
     *
     * @return o datagrama, ou {@code null} se não for UDP válido.
     */
    public static UdpPacket parseUdp(byte[] packet, int length) {
        if (packet == null || length < 8) {
            return null;
        }
        int version = (packet[0] >> 4) & 0x0F;
        try {
            if (version == 4) {
                int ihl = (packet[0] & 0x0F) * 4;
                if (ihl < 20 || length < ihl + 8) {
                    return null;
                }
                if ((packet[9] & 0xFF) != PROTO_UDP) {
                    return null;
                }
                int totalLen = u16(packet, 2);
                int ipEnd = totalLen >= ihl + 8 && totalLen <= length
                        ? totalLen : length;
                UdpPacket p = new UdpPacket();
                p.ipv6 = false;
                p.srcIp = copy(packet, 12, 4);
                p.dstIp = copy(packet, 16, 4);
                fillUdp(p, packet, ihl, ipEnd);
                return p;
            } else if (version == 6) {
                if (length < 40 + 8) {
                    return null;
                }
                if ((packet[6] & 0xFF) != PROTO_UDP) {
                    return null;
                }
                int payloadLen = u16(packet, 4);
                int ipEnd = 40 + payloadLen;
                if (ipEnd > length || payloadLen < 8) {
                    ipEnd = length;
                }
                UdpPacket p = new UdpPacket();
                p.ipv6 = true;
                p.srcIp = copy(packet, 8, 16);
                p.dstIp = copy(packet, 24, 16);
                fillUdp(p, packet, 40, ipEnd);
                return p;
            }
        } catch (IndexOutOfBoundsException e) {
            return null;
        }
        return null;
    }

    private static void fillUdp(UdpPacket p, byte[] packet, int off, int ipEnd) {
        p.srcPort = u16(packet, off);
        p.dstPort = u16(packet, off + 2);
        int udpLen = u16(packet, off + 4);
        int available = ipEnd - (off + 8);
        int payloadLen = udpLen >= 8 ? Math.min(udpLen - 8, available) : available;
        if (payloadLen < 0) {
            payloadLen = 0;
        }
        p.payload = copy(packet, off + 8, payloadLen);
    }

    public static boolean isDns(UdpPacket p) {
        return p != null && p.dstPort == DNS_PORT;
    }

    /**
     * Monta o pacote IP+UDP de resposta trocando origem/destino:
     * origem = IP/porta de destino da consulta e vice-versa.
     */
    public static byte[] buildUdpResponse(UdpPacket request, byte[] payload) {
        if (request.ipv6) {
            byte[] pkt = new byte[40 + 8 + payload.length];
            pkt[0] = 0x60;
            putU16(pkt, 4, 8 + payload.length);
            pkt[6] = PROTO_UDP;
            pkt[7] = 64;
            System.arraycopy(request.dstIp, 0, pkt, 8, 16);
            System.arraycopy(request.srcIp, 0, pkt, 24, 16);
            writeUdpHeader(pkt, 40, request.dstPort, request.srcPort, payload);
            int csum = udpChecksum(pkt, 8, 16, 40, 8 + payload.length);
            putU16(pkt, 40 + 6, csum);
            return pkt;
        } else {
            byte[] pkt = new byte[20 + 8 + payload.length];
            pkt[0] = 0x45;
            putU16(pkt, 2, 20 + 8 + payload.length);
            pkt[6] = 0x40; // Don't Fragment
            pkt[8] = 64; // TTL
            pkt[9] = PROTO_UDP;
            System.arraycopy(request.dstIp, 0, pkt, 12, 4);
            System.arraycopy(request.srcIp, 0, pkt, 16, 4);
            putU16(pkt, 10, internetChecksum(pkt, 0, 20));
            writeUdpHeader(pkt, 20, request.dstPort, request.srcPort, payload);
            int csum = udpChecksum(pkt, 12, 4, 20, 8 + payload.length);
            putU16(pkt, 20 + 6, csum);
            return pkt;
        }
    }

    private static void writeUdpHeader(byte[] pkt, int off, int srcPort,
                                       int dstPort, byte[] payload) {
        putU16(pkt, off, srcPort);
        putU16(pkt, off + 2, dstPort);
        putU16(pkt, off + 4, 8 + payload.length);
        putU16(pkt, off + 6, 0); // checksum preenchido depois
        System.arraycopy(payload, 0, pkt, off + 8, payload.length);
    }

    /**
     * Checksum UDP com pseudo-cabeçalho (obrigatório no IPv6).
     * {@code ipOff} aponta para o endereço de origem e {@code ipAddrLen}
     * é o tamanho de UM endereço (4 ou 16) — origem e destino são
     * contíguos no cabeçalho, então somamos os dois de uma vez.
     * O pseudo-cabeçalho termina com protocolo/Next Header e comprimento
     * nos dois casos (no IPv6 o comprimento de 32 bits tem a metade alta
     * zero porque pacotes DNS são bem menores que 64 KiB).
     */
    private static int udpChecksum(byte[] pkt, int ipOff, int ipAddrLen,
                                   int udpOff, int udpLen) {
        long sum = wordsSum(pkt, ipOff, ipAddrLen * 2);
        sum += PROTO_UDP + udpLen;
        sum += wordsSum(pkt, udpOff, udpLen);
        return finishChecksum(sum);
    }

    private static int internetChecksum(byte[] pkt, int off, int len) {
        return finishChecksum(wordsSum(pkt, off, len));
    }

    private static int finishChecksum(long sum) {
        int result = fold(sum);
        return result == 0 ? 0xFFFF : result;
    }

    private static int fold(long sum) {
        while ((sum >> 16) != 0) {
            sum = (sum & 0xFFFF) + (sum >> 16);
        }
        return (int) (~sum & 0xFFFF);
    }

    /** Soma as palavras de 16 bits de {@code pkt[off, off+len)}. */
    private static long wordsSum(byte[] pkt, int off, int len) {
        long sum = 0;
        int i = 0;
        while (i + 1 < len) {
            sum += u16(pkt, off + i);
            i += 2;
        }
        if (i < len) {
            sum += (pkt[off + i] & 0xFF) << 8;
        }
        return sum;
    }

    private static byte[] copy(byte[] src, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(src, off, out, 0, len);
        return out;
    }

    static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) (v >> 8);
        b[off + 1] = (byte) v;
    }
}
