package br.felipe.hblock;

import java.nio.charset.StandardCharsets;

/**
 * Parser/construtor mínimo de mensagens DNS (RFC 1035), só o necessário
 * para o filtro local: ler a pergunta (QNAME/QTYPE) e montar a resposta
 * de bloqueio (ou SERVFAIL) reutilizando a pergunta original.
 *
 * <p>Puro (sem Android), para poder ser testado na JVM.
 *
 * <p>Respostas para domínio bloqueado:
 * <ul>
 *   <li>QTYPE A (1)   → um registro A apontando para 0.0.0.0;</li>
 *   <li>QTYPE AAAA(28)→ um registro AAAA apontando para :: (todo zero);</li>
 *   <li>qualquer outro tipo (MX, TXT, HTTPS/65, SVCB...) → NODATA
 *       (ANCOUNT=0, NOERROR): não inventamos registro de tipo errado —
 *       a aplicação trata como "sem registro" e segue a vida.</li>
 * </ul>
 */
public final class DnsPacket {

    public static final int TYPE_A = 1;
    public static final int TYPE_AAAA = 28;

    private static final int FLAG_QR = 0x8000;
    private static final int FLAG_RA = 0x0080;

    private DnsPacket() {
    }

    /** Pergunta extraída de uma consulta DNS. */
    public static final class Question {
        public int id;
        public int flags;
        public String name;
        public int type;
        public int dnsClass;
        /** Offset logo após a pergunta na mensagem original. */
        public int questionEnd;
    }

    /**
     * Analisa a (primeira) pergunta de uma consulta DNS.
     *
     * @return a pergunta, ou {@code null} se a mensagem for inválida, for
     *         uma resposta (QR=1), não tiver exatamente 1 pergunta ou o
     *         nome estiver malformado. Nomes {@code null} devem ser
     *         simplesmente descartados pelo chamador.
     */
    public static Question parseQuestion(byte[] msg) {
        if (msg == null || msg.length < 12) {
            return null;
        }
        int flags = u16(msg, 2);
        if ((flags & FLAG_QR) != 0) {
            return null; // é resposta, não consulta
        }
        int qdCount = u16(msg, 4);
        if (qdCount != 1) {
            return null; // consultas do sistema sempre têm 1; o resto repassa
        }
        StringBuilder name = new StringBuilder();
        int pos = readName(msg, 12, name);
        if (pos < 0 || pos + 4 > msg.length) {
            return null;
        }
        Question q = new Question();
        q.id = u16(msg, 0);
        q.flags = flags;
        q.name = name.toString();
        q.type = u16(msg, pos);
        q.dnsClass = u16(msg, pos + 2);
        q.questionEnd = pos + 4;
        return q;
    }

    /**
     * Lê um nome DNS (rótulos terminados em zero, com suporte a ponteiros
     * de compressão 0xC0) a partir de {@code offset}.
     *
     * @return offset logo após o nome <i>no ponto original</i> (após o
     *         ponteiro, se houver), ou {@code -1} se malformado.
     */
    private static int readName(byte[] msg, int offset, StringBuilder out) {
        int pos = offset;
        int resume = -1;
        int jumps = 0;
        while (true) {
            if (pos < 0 || pos >= msg.length) {
                return -1;
            }
            int len = msg[pos] & 0xFF;
            if (len == 0) {
                pos++;
                break;
            }
            if ((len & 0xC0) == 0xC0) {
                if (pos + 1 >= msg.length) {
                    return -1;
                }
                int pointer = ((len & 0x3F) << 8) | (msg[pos + 1] & 0xFF);
                if (resume < 0) {
                    resume = pos + 2;
                }
                if (pointer >= msg.length || ++jumps > 10) {
                    return -1;
                }
                pos = pointer;
                continue;
            }
            if ((len & 0xC0) != 0 || len > 63 || pos + 1 + len > msg.length) {
                return -1;
            }
            if (out.length() > 0) {
                out.append('.');
            }
            out.append(new String(msg, pos + 1, len, StandardCharsets.US_ASCII));
            pos += 1 + len;
        }
        return resume >= 0 ? resume : pos;
    }

    /** Monta a resposta NOERROR para um domínio bloqueado. */
    public static byte[] buildBlockedResponse(byte[] query, Question q) {
        boolean aaaa = q.type == TYPE_AAAA;
        boolean a = q.type == TYPE_A;
        int answerCount = (a || aaaa) ? 1 : 0;

        int questionLen = q.questionEnd - 12;
        int answerLen = a ? 16 : aaaa ? 28 : 0;
        byte[] resp = new byte[12 + questionLen + answerLen];

        putU16(resp, 0, q.id);
        // QR=1, RA=1, RCODE=0; preserva RD/opcode da consulta.
        putU16(resp, 2, (q.flags & 0x7900) | FLAG_QR | FLAG_RA);
        putU16(resp, 4, 1); // QDCOUNT
        putU16(resp, 6, answerCount); // ANCOUNT
        putU16(resp, 8, 0); // NSCOUNT
        putU16(resp, 10, 0); // ARCOUNT
        System.arraycopy(query, 12, resp, 12, questionLen);

        if (a || aaaa) {
            int p = 12 + questionLen;
            resp[p] = (byte) 0xC0; // ponteiro para o nome na pergunta
            resp[p + 1] = 0x0C;
            putU16(resp, p + 2, q.type);
            putU16(resp, p + 4, 1); // CLASS IN
            putU32(resp, p + 6, 60); // TTL 60s (bloqueio não precisa durar)
            if (a) {
                putU16(resp, p + 10, 4);
                // RDATA 0.0.0.0 já está zerado no array novo.
            } else {
                putU16(resp, p + 10, 16);
                // RDATA :: já está zerado no array novo.
            }
        }
        return resp;
    }

    /** Monta uma resposta SERVFAIL (RCODE=2), ex.: upstream não respondeu. */
    public static byte[] buildServFailResponse(byte[] query, Question q) {
        int questionLen = q.questionEnd - 12;
        byte[] resp = new byte[12 + questionLen];
        putU16(resp, 0, q.id);
        putU16(resp, 2, (q.flags & 0x7900) | FLAG_QR | FLAG_RA | 2);
        putU16(resp, 4, 1);
        putU16(resp, 6, 0);
        putU16(resp, 8, 0);
        putU16(resp, 10, 0);
        System.arraycopy(query, 12, resp, 12, questionLen);
        return resp;
    }

    /** Monta uma consulta DNS mínima para {@code name} (um label por ponto, sem compression), tipo {@code type}. */
    public static byte[] buildQuery(int id, String name, int type) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(id >> 8);
        out.write(id & 0xFF);
        out.write(0x01); // flags: RD
        out.write(0x00);
        out.write(0);    // QDCOUNT = 1
        out.write(0); out.write(0); // ANCOUNT
        out.write(0); out.write(0); // NSCOUNT
        out.write(0); out.write(0); // ARCOUNT
        for (String label : name.split("\\.")) {
            out.write(label.length());
            for (int i = 0; i < label.length(); i++) {
                out.write(label.charAt(i));
            }
        }
        out.write(0); // null
        out.write(type >> 8);
        out.write(type & 0xFF);
        out.write(0); out.write(0x01); // class IN
        return out.toByteArray();
    }

    static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) (v >> 8);
        b[off + 1] = (byte) v;
    }

    static void putU32(byte[] b, int off, long v) {
        b[off] = (byte) (v >> 24);
        b[off + 1] = (byte) (v >> 16);
        b[off + 2] = (byte) (v >> 8);
        b[off + 3] = (byte) v;
    }
}
