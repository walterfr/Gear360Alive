# Frente 2 — Pesquisa: UPnP `Browse` Incremental na Gear 360 (SM-R210)

Data: 2026-12-25  
Escopo: diagnóstico do bloqueio de disparo durante o carregamento da galeria (`mediaLane` + `Browse(100)`), comparação com implementações de referência Samsung `SEC_RVF`/UPnP e plano de medição segura antes de alterar o app.

---

## 1. Achados em referências externas (`SEC_RVF` / UPnP `ContentDirectory`)

Resumo obtido via pesquisa web sobre os três projetos solicitados (sem acesso ao código-fonte bruto além dos resumos e documentação pública indexados):

- **`IstvanSafar/SamsungCameraDownloader`** (`samsung_link.py`, engenharia reversa do APK legado `com.samsungimaging.filesharing` para câmeras Samsung Wi-Fi 2012–2015):
  - Usa a ação SOAP padrão `urn:schemas-upnp-org:service:ContentDirectory:1#Browse` para percorrer diretórios da câmera antes do download via HTTP.
  - Pagina explicitamente com `StartingIndex` (índice base 0) e `RequestedCount` (tamanho do lote) em chamadas sequenciais.
  - Em clientes Python com stdlib para o servidor embarcado da câmera, adota timeouts explícitos de socket e controle explícito de `Connection: close` para evitar travamentos por conexões encerradas abruptamente pela câmera.
- **`PhilippMundhenk/SamsungCameraServer`** (`cambackup` / `SamsungChannelServer`, servidor UPnP/DLNA de backup automático para câmeras Samsung NX):
  - Implementa descoberta SSDP, stub de `MediaServer` UPnP (`ContentDirectory` com `Browse`, `StartingIndex`, `NumberReturned`, `TotalMatches`) e camada de eventos GENA (`SUBSCRIBE` com cabeçalho `TIMEOUT`, ex.: `Second-1800`, e `NOTIFY`), reforçando que o protocolo Samsung segue o fluxo padrão UPnP com controle explícito de timeouts por requisição.
- **`ge0rg/samsung-nx-hacks`** (pesquisa de Georg Lukas em `op-co.de` sobre NX300/NX2000):
  - Documenta o serviço `ContentDirectory:1` exposto na porta `7676` (`/smp_2_` descrição, `/smp_3_` SCPD, `/smp_4_` controle SOAP, `/smp_5_` `eventSubURL` para `SUBSCRIBE`/`NOTIFY`) e transferência de mídia na porta `7679`.
  - Registra o cabeçalho `User-Agent: SEC_RVF_<MAC>_...` e o uso dos argumentos padrão de `Browse` (`ObjectID`, `BrowseFlag`, `StartingIndex`, `RequestedCount`, `SortCriteria`).

**Conclusão prática para a SM-R210:** o `Browse` do firmware original suporta paginação padrão via `StartingIndex`/`RequestedCount` + `TotalMatches` (já comprovada em lotes de 50 por `tools/stock_probe/list_media.py`), e cada chamada SOAP deve permanecer sequencial sobre conexões curtas (`Connection: close`), sem paralelismo de sockets contra a porta `7676`.

---

## 2. Causa raiz do bloqueio em `StockCameraController`

No estado atual de [StockClient.kt](file:///x:/Android%20Projetos/Gear360%20Alive/app/src/main/java/com/simoneluconi/revive360/protocol/StockClient.kt) e [StockCameraController.kt](file:///x:/Android%20Projetos/Gear360%20Alive/app/src/main/java/com/simoneluconi/revive360/link/StockCameraController.kt):

1. `StockSessionAction.BrowseAllMedia` envia um único `Browse` em `ObjectID=8` com `StartingIndex=0` e `RequestedCount=100`.
2. `openMedia()` executa `mediaLane.withLock { withContext(Dispatchers.IO) { client.browseMedia(session) } }`, mantendo o `Mutex` `mediaLane` travado durante `ensureMode(ChangeToML)` (inclui `Thread.sleep(3000)` na primeira entrada) e durante toda a resposta XML de até 100 itens.
3. Quando o usuário aperta o botão da câmera durante esse período, a thread `stock-events` recebe `NOTIFY` com `OperationState=CaptureStartToML`, responde `200 OK` ao HTTP `NOTIFY` e invoca `onCaptureRequest(client, session)`.
4. `onCaptureRequest()` tenta adquirir o mesmo `mediaLane.withLock` para enviar `client.answerShutter(session)` (`X_ControllerStatus` com `Idle`, `Stop`, `NA`).
5. Resultado observado pelo dono (2026-12-09): **o disparo só acontece depois que a listagem completa de até 100 itens termina e libera `mediaLane`**. A grade lazy na UI reduziu apenas os downloads posteriores de miniaturas, sem fatiar o `Browse` inicial.

---

## 3. Desenho proposto para `Browse` incremental em `StockCameraController`

Objetivo: reduzir a latência máxima de retenção de `mediaLane` de "lista inteira (100 itens)" para "uma página pequena (ex.: 10 itens)", **sem abrir sockets concorrentes** para a câmera.

1. **Paginação por página fora da trava contínua:**
   - Substituir a chamada única `Browse(0, 100)` por um método paginado `browsePage(session, start, count)` (ex.: `pageSize = 10`).
   - Adquirir `mediaLane.withLock` **uma vez por página**:
     - Na primeira página (`start == 0`), `ensureMode(session, ChangeToML)` + `Browse(start=0, count=10)`.
     - Ao sair do `withLock`, atualizar imediatamente `_state.media` com os itens já obtidos (exibição progressiva na UI) e ceder um pequeno intervalo (`delay(pauseMs)`, ex.: `50–100 ms`) antes de solicitar a próxima página.
   - Repetir com `start += returned` enquanto `returned > 0`, `start < totalMatches`, `request == mediaRequest.get()`, `cameraSession === session` e não houver captura ativa.
2. **Preempção cooperativa para `onCaptureRequest()`:**
   - Como `mediaLane` é liberado ao fim de cada página, `onCaptureRequest()` entra na fila do `Mutex` e aguarda no máximo a página em curso (10 itens) para enviar `X_ControllerStatus(Idle, Stop, NA)`.
   - Adicionar um sinal simples (ex.: `capturePending` / incremento de geração da listagem quando `answerShutter` retornar `Start`) para o loop de paginação interromper imediatamente as páginas restantes após o disparo, evitando que novas páginas atrasem o ciclo de rearme (`8 s` -> `status()` -> `2 s` -> `changeToML`).
   - Durante `thumbnail()`, manter `withLock` por miniatura apenas quando `capturePending` for falso, evitando que uma fila de miniaturas atrase `answerShutter`.
3. **Zero concorrência de rede:**
   - Todas as chamadas SOAP e HTTP na câmera continuam estritamente serializadas por `mediaLane`. O ganho vem da granularidade da trava (página a página), não de requisições paralelas.

---

## 4. Payload SOAP exato, risco e plano de recuperação

Script de sondagem preparado em [browse_paged_step.py](file:///x:/Android%20Projetos/Gear360%20Alive/tools/stock_probe/browse_paged_step.py) (dry-run por padrão, somente stdlib + módulos irmãos de `tools/stock_probe/`).

### Sequência e payloads enviados no `--send`

1. Listener local `NOTIFY` em `:<8059>/evetSub` (somente leitura; **não envia `X_ControllerStatus`**).
2. `SUBSCRIBE /smp_5_` com `TIMEOUT: Second-120`, aguarda `2 s`.
3. `POST /smp_4_` (`SOAPACTION: "urn:schemas-upnp-org:service:ContentDirectory:1#SetOperationState"`), aguarda `3 s`:
   ```xml
   <?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:SetOperationState xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1"><StateEvent>changeToML</StateEvent></u:SetOperationState></s:Body></s:Envelope>
   ```
4. `POST /smp_4_` (`SOAPACTION: "urn:schemas-upnp-org:service:ContentDirectory:1#Browse"`) em páginas de `RequestedCount=10` (pausa padrão `100 ms` entre páginas, até `20` páginas):
   ```xml
   <?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1"><ObjectID>8</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter><StartingIndex>0</StartingIndex><RequestedCount>10</RequestedCount><SortCriteria></SortCriteria></u:Browse></s:Body></s:Envelope>
   ```
5. Encerra o listener local com **ZERO `UNSUBSCRIBE`** (a assinatura expira sozinha em 120 s sem derrubar o Wi-Fi da câmera).

### Avaliação de risco

- **Risco baixo:** `SetOperationState(changeToML)` e `Browse(ObjectID=8)` já pertencem ao conjunto validado na SM-R210 (`ml_step.py`, `list_media.py`). A variação testada é `RequestedCount=10` com `StartingIndex` incremental e pausa curta entre páginas.
- **Cuidados obrigatórios:**
  - **Modo `Photo` obrigatório:** em `Video`, `changeToML` já travou a câmera (2026-11-12). O script bloqueia envio fora de `Photo`, bateria `< 20%` ou cartão inválido/sem espaço via `shot_once.problems()`.
  - **Não pressionar o botão no primeiro teste de latência:** como `browse_paged_step.py` é somente observação (não envia `X_ControllerStatus`), apertar o botão durante o teste deixaria a câmera esperando resposta (`CaptureStartToML`).
  - **Sem `UNSUBSCRIBE`:** nunca enviar, pois desliga o Wi-Fi do modo "Connect to iOS" em 4–11 s (validado em 2026-11-14).

### Plano de recuperação

- Em qualquer página com `status != 200`, erro de socket ou `returned == 0`, o script interrompe o loop imediatamente (sem retentativa cega), fecha apenas o servidor local `NOTIFY` e verifica `soap_query.healthy(source)`.
- Caso o serviço UPnP da porta `7676` pare de responder, aguardar 60 s sem tráfego adicional; persistindo, reativar **"Connect to iOS"** no menu da câmera ou reiniciar a câmera fisicamente (nenhuma escrita no cartão ou firmware é realizada).

---

## 5. Checklist de aprovação para teste em câmera real (`docs/HANDOFF_CLAUDE.md`, passos 3–4)

- [x] `python tools/stock_probe/browse_paged_step.py --self-test` aprovado localmente (servidor falso, paginação, limites, NOTIFY entre páginas e zero `UNSUBSCRIBE`/`X_ControllerStatus`).
- [x] `python tools/stock_probe/browse_paged_step.py --page-size 10` (dry-run) validado.
- [ ] Revisar com o dono os payloads e o risco desta nota antes de qualquer envio.
- [ ] Confirmar SM-R210 no modo **"Connect to iOS"**, modo físico **Photo**, bateria `>= 20%`, cartão externo com espaço, e PC já conectado à rede `Gear 360(7F97)` (sem reconexão forçada se já conectado).
- [ ] Obter autorização explícita (`"Sim, enviar"`) para rodar **uma vez** `python tools/stock_probe/browse_paged_step.py --send --page-size 10 --max-pages 20 --pause-ms 100`.
- [ ] Registrar o JSON salvo em `tools/stock_probe/reports/browse-paged-*.json` e os tempos por página em `docs/PLANO.md` seção 13 antes de implementar a paginação no app Android.
