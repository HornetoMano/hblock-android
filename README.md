# hBlock Android

Bloqueio de anúncios, rastreadores e malware no Android usando a lista oficial do
[hBlock](https://github.com/hectorm/hblock) — **sem root**, sem servidor e sem
conta. É o equivalente Android do `hblock.sh` do PC, adaptado ao fato de que o
Android não tem um `/etc/hosts` editável pelo usuário.

> **Aviso sobre o que é / não é:** este app filtra o **DNS do sistema**. Ele não
> é um produto de segurança certificado e não substitui antivírus. Bloqueadores
> baseados em DNS têm limites conhecidos (listados abaixo).

## Como funciona

```
app consulta um domínio
  └─► sistema pergunta ao DNS ──► VPN local (10.10.10.2) deste app
        ├─ domínio na lista hBlock ──► resposta sintética 0.0.0.0 / :: / NODATA
        └─ domínio liberado ────────► consulta repassada em paralelo ao
                                      DNS da sua rede + upstream da tela
                                      (padrão 1.1.1.1) + 8.8.8.8
                                      e a resposta volta para o app
```

1. O app sobe uma `VpnService` **local** (nenhum tráfego sai para um servidor
   nosso — não existe servidor). O túnel anuncia `10.10.10.2` como DNS do
   sistema e captura **somente** o tráfego destinado a esse IP (rota `/32`);
   todo o resto do tráfego (sites, jogos, IPv6) segue o caminho normal.
   É a mesma técnica de bloqueadores DNS leves como o DNS66.
2. A lista é baixada de `https://hblock.molinero.dev/hosts_domains.txt`
   (build oficial do hBlock, ~500 mil domínios), ordenada e mantida em memória
   como um array ordenado com **busca binária** (~2 µs por consulta).
3. Um domínio bloqueado bloqueia também seus **subdomínios** (herança típica
   de filtros DNS; no arquivo `hosts` do PC isso não existe). Domínios que
   você liberar na allowlist são consultados normalmente (com os subdomínios).
4. Consultas liberadas são repassadas **em paralelo** via UDP/53 para os
   DNS da **rede original** (roteador/ISP, capturados antes de a VPN subir —
   o caminho que a rede já prova que funciona), para o upstream configurável
   na tela (padrão `1.1.1.1` da Cloudflare) e para `8.8.8.8`; o primeiro que
   responder vence. Se o UDP falhar em todos (rede que bloqueia/sequestra DNS
   público, comum em ISPs), há fallback para TCP/53. Isso existe porque usar
   só DNS público sequencial com timeout longo fazia "ativar e nada conectar"
   nessas redes.

**Privacidade:** o único destino dos seus dados é (a) o servidor do hBlock ao
baixar a lista, (b) o GitHub ao verificar atualização do app e (c) os DNS
upstream (o da sua rede e o que **você** configurou), que recebem as consultas
dos domínios liberados, como qualquer DNS recursivo receberia.
Não há coleta, analytics nem servidor intermediário.

## Uso

1. Instale o APK (`app/build/outputs/apk/debug/app-debug.apk`).
2. Abra o app e toque em **Baixar / atualizar lista do hBlock** (±11 MB, uma vez).
3. Toque em **Ativar bloqueio** e confirme o diálogo de permissão da VPN.
4. Pronto. A tela mostra quantas consultas passaram e quantas foram bloqueadas.

- **Atualizar a lista:** baixe de novo quando quiser; se o bloqueio estiver
  ativo, a lista nova entra em vigor na hora, sem reiniciar a VPN.
- **Falso positivo:** digite o domínio em "Permitir um domínio" →
  **Adicionar à allowlist**. Vale para o domínio e subdomínios, e persiste
  entre reinicializações. **Limpar allowlist** remove tudo.
- **Parar:** botão **Parar bloqueio** (ou revogar a VPN nas configurações do Android).
- **Tema:** botão **Tema** alterna Sistema (segue o modo escuro do aparelho)
  → Claro → Escuro, com a escolha salva e aplicada pelo `AppCompatDelegate`
  já na abertura do app (`HBlockApplication`). A interface é Material Design 3
  (toolbar, cards, botões e campos do Material Components, cores dinâmicas
  do sistema no Android 12+).
- **Não ativa / cai sozinho:** a tela agora mostra `◌ Ativando…` enquanto o
  túnel sobe e guarda o último erro de ativação em vermelho, com a **etapa**
  em que falhou (serviço iniciado → carregando a lista → abrindo o túnel →
  lendo pacotes; o último registro também fica na linha de diagnóstico).
  Sobrevive ao fechamento do app — copie esse texto se for reportar. Em muitas ROMs
  (Xiaomi, Samsung…) a causa é a otimização de bateria matando o serviço:
  use o botão **Bateria: permitir em segundo plano**. Confira também se
  outra VPN/"sempre ativa" não está configurada nas configurações do Android.
- **Atualizar o app:** botão **Verificar atualização do app** consulta a
  última release no GitHub; havendo versão nova, baixa o APK para a pasta
  Downloads (notificação do sistema) — tocar nela abre o instalador.

## Limitações (leia antes de culpar o app)

| Limitação | Por quê / o que fazer |
|---|---|
| DNS-over-HTTPS (DoH) de navegador/app contorna | DoH vai para a porta 443; nenhum filtro DNS local enxerga. Desative o "DNS seguro" do navegador se quiser o bloqueio nele. |
| **DNS privado do Android** (DoT, porta 853) contorna | Vá em Configurações → Rede → **DNS privado** e deixe em **Desligado** (ou Automático). |
| Apps com resolvedor próprio / IP fixo contornam | Comportamento de alguns apps/jogos; não há como filtrar sem inspeção completa de tráfego. |
| IPv6 de apps que usam DNS IPv6 próprio | Nosso DNS anunciado é IPv4; o tráfego IPv6 normal não é afetado, mas também não é filtrado. |
| Falsos positivos da lista (~507 mil domínios hoje) | A lista é a oficial do hBlock; falsos positivos se resolvem na allowlist reportando ao mantenedor da fonte original. |
| Consumo de memória | A lista em memória ocupa dezenas de MB (uso típico OK em aparelhos com 3 GB+ de RAM). |
| Uma VPN por vez no Android | Com este bloqueio ativo, outra VPN (corporativa etc.) não roda ao mesmo tempo. |

## Problemas comuns

- **"Nenhuma lista baixada" ao ativar:** baixe a lista primeiro (passo 2) — o
  botão de ativar já faz isso automaticamente na primeira vez.
- **Nada é bloqueado:** confirme (1) ícone de chave/VPN na barra de status,
  (2) DNS privado desligado, (3) a estatística "Bloqueadas" subindo ao abrir
  um app com anúncios.
- **Quebrou um site/app:** adicione o domínio à allowlist — não precisa
  reiniciar nada.
- **O Android mata o bloqueio sozinho:** use o botão
  **Bateria: permitir em segundo plano** no app (tira o app da otimização de
  bateria, que em várias ROMs encerra o serviço).
- **Sem internet após ativar:** olhe a linha de diagnóstico na tela
  (`Upstream: …` + `Última consulta liberada: …`). Se mostrar
  `falhou em todos (…)` com `OK 0 • falhas N > 0`, nenhum DNS respondeu
  para consultas de domínios liberados — causa comum: rede sem acesso à
  internet, ou rede que bloqueia/sequestra os DNS (o app tenta o DNS da
  rede primeiro). Troque o DNS upstream na tela (ex.: `8.8.8.8`) ou
  desligue o bloqueio nessas redes. Se o túnel cair por dentro, o serviço
  o derruba de vez (a internet volta ao normal em vez de ficar com um
  DNS morto).

## Arquitetura

```
br.felipe.hblock
├── HBlockApplication.java  Aplica o modo de tema salvo antes das telas (Material 3 dia/noite)
├── MainActivity.java       Tela única: baixar lista, ligar/desligar, stats, allowlist, tema, atualizar app
├── HBlockVpnService.java   VpnService local: túnel /32, loop de pacotes, repasse upstream em paralelo
├── BlocklistStore.java     Download/validação/persistência da lista e da allowlist
├── DomainList.java         Parser do formato hBlock (domínios e hosts) + busca binária [puro]
├── DnsPacket.java          Parser/construtor de mensagens DNS (RFC 1035) [puro]
├── VersionUtils.java       Comparação de versões para o botão de atualização [puro]
└── IpPacket.java           Pacotes IP/UDP do túnel, checksums IPv4/IPv6 [puro]
```

Interface com AndroidX só para o Material Design 3 (`appcompat:1.6.1` +
`material:1.11.0`, API 21+, Java 17) — o restante continua usando só o
framework/renderização própria de pacotes. As quatro classes marcadas
`[puro]` não importam Android (nem AndroidX) e foram testadas na JVM
(parser da lista real, respostas DNS, checksums, versões).

Dados locais (pasta interna do app):

- `hblock_domains.txt` — lista baixada, um domínio por linha, ordenada
- `allowlist.txt` — domínios que você liberou

## Compilação

Pré-requisitos: JDK 17+ e Android SDK (API 34). Neste ambiente:

```sh
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk   # ajuste para o seu JDK
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

> Detalhe de ambiente: `/usr/lib/jvm/java-17-openjdk` aqui é só JRE (sem
> `javac`); por isso o build usa o JDK 21 instalado.

Release assinado e minificação ficam para depois (o `proguard-rules.pro` já
está no lugar; hoje `isMinifyEnabled = false`).

## Licença e créditos

App de uso local/pessoal. A lista pertence ao projeto
[hBlock](https://github.com/hectorm/hblock) (scripts e listas sob suas
respectivas licenças — veja o repositório oficial). Este app apenas consome
as builds públicas já geradas pelo projeto em
[hblock.molinero.dev](https://hblock.molinero.dev).
