# AGENTS.md — Gear360 Alive

Repositório Oficial: [`walterfr/Gear360Alive`](https://github.com/walterfr/Gear360Alive)

Referência técnica para transformar a Samsung Gear 360 em uma câmera moderna com experiência estilo **Insta360**.

## Regras obrigatórias

**O plano vigente é [`docs/PLANO.md`](docs/PLANO.md). Onde este arquivo divergir dele, vale o plano.**

- A câmera do projeto é única e fica no **firmware original**. Não escrever `.bin`, `fwupgrade.txt`, `info.tg` ou `cmd.tg` no cartão, não executar `install.sh`, nem usar `camera/`.
- Nunca enviar `X_SetFormat` ou `X_SetReset`, nem qualquer ação fora da lista permitida.
- Comando novo à câmera: revisar argumentos, testar um por vez, registrar o resultado e ter aprovação do dono da câmera.
- Originais nunca são alterados. Apagar da câmera exige confirmação.
- Funções não validadas em câmera real ficam atrás de `Features.EXPERIMENTAL`.

---

## 0. Estado atual e como continuar (2026-12-09)

Leia [`docs/HANDOFF_CLAUDE.md`](docs/HANDOFF_CLAUDE.md) primeiro para o estado de 2026-12-09 e próximos passos. Detalhes de cada teste estão em `docs/PLANO.md`, seção 13.

### Repositório

- Branch única: `main` (`origin`, `walterfr/Gear360Alive`), um commit atrás de `origin/main` (`c49c8c2`, doc de apoio), com alterações locais não commitadas em seis arquivos. Não descartar nem sobrescrever; não criar branch sem pedido do dono.
- Commits mais recentes: `cbde087` (sessão única renovada, sem `UNSUBSCRIBE`), `79cf12e` (galeria: sessão dispensada no meio da listagem, tique de "já salvo"), `f9d6a52` (galeria no controlador, miniaturas em fila), e o commit desta atualização.
- Testes: `./gradlew :app:testDebugUnitTest` dá 98 testes, 0 falhas, 1 ignorado (2026-12-05); 16 scripts `tools/stock_probe` passam em `--self-test`. APK instalado no tablet foi compilado temporariamente com `EXPERIMENTAL=true`; fonte deve ficar `false`. `StockSafetyTest` exige `Features.EXPERIMENTAL = false` no estado final.
- APK de teste para o tablet: troque `EXPERIMENTAL` para `true` em `ui/Features.kt` só se precisar do preview, rode `./gradlew :app:assembleDebug`, devolva a `false` e instale `app/build/outputs/apk/debug/app-debug.apk` com `adb -s <serial> install -r`. A galeria e a foto OSC não dependem de `EXPERIMENTAL`.

### Como trabalhar com o dono

- Respostas em português, curtas. Commit só quando o dono pedir; push e merge também.
- Tarefas com várias frentes: dividir e executar em paralelo com subagentes econômicos (`flash`) em arquivos disjuntos; auditar diff, testes, bordas e segurança da câmera antes de integrar ou finalizar.
- Cada comando novo à câmera: preparar com dry run e self-test, mostrar exatamente o que será enviado e o risco, esperar "Sim, enviar", enviar **uma vez**, registrar o resultado em `docs/PLANO.md`, seção 13.
- Comandos já aprovados para uso no app não autorizam experimentos novos. Captura, troca de modo e qualquer comando que possa alterar estado exigem aprovação específica na conversa.
- O dono opera a câmera e o tablet; pergunte o que a tela da câmera mostrou quando importar. Quando o dono precisar apertar o botão, avise só depois de a sessão estar pronta (o `companion_step.py` dá três bipes no PC).
- Amostras reais ficam em `100PHOTO/` (fora do git). O APK oficial (`com.samsung.android.samsunggear360manager_1.0.22-43...apk`) está na raiz, fora do git: só extrair fatos técnicos do bytecode, nunca copiar código Samsung nem executá-lo.

### Privacidade

- `360_0297.MP4` mostra uma criança: não usar para nada, nem metadados. `360_0295` mostra outras pessoas: não publicar. Comparações só com cenas sem crianças (ex.: `360_0303.JPG`).
- `OpaiData` do `GetInfomation` começa com um identificador da unidade, e `/osc/info` traz o número de série real: não copiar para documentos públicos nem para o repositório.

### Dispositivos

- Câmera: SM-R210, firmware `R210GLU0ARB2_0.81`. Sempre em `192.168.43.1`. Dois modos usados, escolhidos no menu da câmera (Connect), **um de cada vez**:

  | Modo | Rede | Portas | O que dá |
  |---|---|---|---|
  | "Connect to iOS" | `Gear 360(7F97)` | 7676, 7679, 9001 | status, galeria sem fio, preview ao vivo (SOAP da Samsung) |
  | "Connect to Street View" | `Gear 360(7F97).OSC`, senha de 8 dígitos na tela | 80 | foto remota já costurada, HDR (OSC v1) |
- Desligamento automático da câmera: **15 min** sem uso físico (botões, menu). Consultas pela rede não o adiam.
- Tablet de teste: Lenovo TB361FU, Android 16, sem giroscópio, tela apaga em 60 s. Decodifica até 2560x1440; 4K HEVC é recusado. Pacote `io.github.walterfr.gear360alive`; log do app em `files/log/events.txt` (`adb -s <serial> shell run-as io.github.walterfr.gear360alive cat files/log/events.txt`).
- adb sem fio: o nome mDNS é `adb-HND2KQKK-RYUn3l` (às vezes aparece como `adb-HND2KQKK-RYUn3l (2)`), IP `192.168.1.189`, porta muda. Se `adb devices` vier vazio, rode `adb kill-server`, `adb start-server`, espere alguns segundos e rode `adb mdns services`. Com o tablet na rede da câmera não há adb.
- PC: Windows, Python 3.15, Android SDK em `%LOCALAPPDATA%\Android\Sdk`. Entra na câmera com `netsh wlan connect name="Gear 360(7F97)"`, **só se ainda não estiver nela**: o comando desassocia e reassocia, e a saída do único cliente derruba a rede da câmera. No Git Bash, argumentos que começam com `/` são reescritos: por isso `--stream high|bc_high`.
- Modo "Connect to Android" usa Bluetooth e Wi-Fi Direct (`192.168.49.x`, pelo log da C200): não usado nem testado.

### Protocolo do firmware original (validado no R210)

- Portas: 7676 (UPnP/SOAP), 7679 (stream e arquivos da galeria), 9001 (recusa GET direto). Descrição `/smp_2_` (o primeiro GET após pausa pode dar 503: normal). Controle `/smp_4_`, eventos `/smp_5_`. Cabeçalhos `User-Agent: SEC_RVF_ML_02:00:00:00:00:00` e `Access-Method: manual`.
- Consultas seguras: as 10 de `tools/stock_probe/soap_query.py`. O app usa `X_GetSettingInformation` e `X_GetStorage`.
- **Sessão (como o app usa hoje):** um `SUBSCRIBE` por conexão (`CALLBACK: <http://<ip>:8059/evetSub>`, `NT: upnp:event`, `TIMEOUT: Second-120`), **renovado a cada 90 s** com `SUBSCRIBE` só com `SID` e `TIMEOUT` (sem `CALLBACK` nem `NT`). Testado em 2026-11-14: renovações 200, mesmo `SID`.
- **Nunca enviar `UNSUBSCRIBE`.** Em 4 a 11 s a câmera desliga a rede do "Connect to iOS", e ela só volta reativando o menu (confirmado em 2026-11-14). Deixar a assinatura expirar não derruba a rede. Para encerrar, basta parar de renovar.
- **Outras quedas da rede do iOS:** quando o único cliente sai da rede, mesmo por um instante (ex.: o PC reconectando), a câmera também desliga a rede: hipótese forte, três casos em 2026-11-14. Trocar o modo da câmera pelo menu derruba o serviço por uns 5 s, sem tirar o cliente da rede.
- **Preview:** dentro da sessão, `SetOperationState` `changeToRVF` → 3 s → `GetInfomation` (sem argumentos) → 3 s → `GET /livestream_high.avi` (`User-Agent: Android Linux`): `206`, `TTTS`, **1280x640**, 11 Mbps, **cada `00VD` é um JPEG**, 14,985 fps. `GetInfomation` traz também URLs de stream, opções, `LastFileURL`, `FileCount` e `CalData` (iguais ao `opax` dos MP4).
- **Galeria:** dentro da sessão, `SetOperationState` `changeToML` (evento `OperationState=TransitionToML`) → `Browse` do contêiner 8. Arquivos e miniaturas em URLs da porta 7679 dadas pelo `Browse`. Download de 911 KB em 0,23 s.
- **Modo companheiro ("ML Shutter" do app oficial):** com a galeria aberta, o botão da câmera gera `OperationState=CaptureStartToML` e a câmera espera o app. Sem resposta, o botão trava e a câmera pode precisar ser reiniciada. A resposta, **uma vez por sessão**, é `X_ControllerStatus` com `StatusValue=Idle`, `StreamingOperationValue=Stop`, `ChangeStatusValue=NA`: testada em 2026-11-14, 200 em 0,03 s com `FunctionOperationStatus=Start`, e a foto foi gravada. Depois do `Start`, o app oficial relê a galeria por conta própria (não espera `UpldateML`, que não chegou no teste). Só em modo Photo: em Video, o botão inicia uma gravação e `changeToML` travou a câmera.
- **Foto remota pelo modo "Connect to Street View" (OSC v1, porta 80).** `camera.startSession` → `camera.takePicture` (uma vez) → `/osc/commands/status` até `done` (16,2 s) → `camera.closeSession`. Arquivo `SAM_*.JPG` **já costurado pela câmera** (5472x2736, XMP GPano `equirectangular`), diferente das fotos do botão (`360_*.JPG`, 5792x2896, duas lentes). `getOptions` só traz modo `image`, ISO e WB `auto` e HDR: sem controles manuais. `camera.getImage` baixa o arquivo (SHA-256 igual ao do cartão).
- **`Shot` (SOAP) está suspenso:** o único envio (sem sessão) travou o serviço. A foto remota vem pelo OSC ou pelo modo companheiro.
- Comandos OSC permitidos até agora: `camera.startSession`, `camera.getOptions`, `camera.takePicture`, `camera.closeSession`, `camera.getImage`, `/osc/state` e `/osc/commands/status`. Ainda não testados: `listImages`, `getMetadata`, `setOptions` (HDR), `delete` (exige confirmação do dono).
- Bloqueadas sempre: `X_SetFormat`, `X_SetReset`, `X_LogDumpOperation`, `X_SetSDKSupport`, `X_SetControllerInformation` (devolve `FotaUrlValue`), `ImportResource`, `X_SyncList`, `SetTotalCopyItems`, `X_MakePlaybackFile`. `GetIP` dá 401. `X_GetDeviceStatus` e `GetInfomation` não são consultas puras.

### Ferramentas (`tools/stock_probe/`, relatórios em `reports/`, fora do git)

- Todos têm dry run por padrão, `--send` para enviar e `--self-test` contra câmera falsa. Nenhum envia `UNSUBSCRIBE`, exceto os passos antigos de `session_step.py`.
- `probe.py` (sonda só leitura), `soap_query.py` (consultas), `list_media.py`, `shot_once.py` (**não usar `--send`**).
- `session_step.py --step subscribe|rvf|info|stream [--stream high|bc_high]`: os passos de 2026-11-07, que terminam com `UNSUBSCRIBE` e por isso derrubam a rede; não usar sem motivo.
- `osc_step.py --step options|picture|image` (modo Street View).
- `osc_extended_step.py --step list|metadata|hdr [--file NOME] [--entry-count N] [--hdr off|hdr]` (modo Street View; allow-list sem `delete`/`reset`, `setOptions` só `hdr` se listado em `hdrSupport`, remove `serialNumber`).
- `ml_step.py` (galeria), `listen_button_events.py` (eventos do botão), `measure_keepalive.py` (desligamento automático), `download_file.py`.
- `browse_paged_step.py [--page-size N] [--max-pages N] [--pause-ms N]`: `Browse` paginado em `ObjectID=8` observando `NOTIFY` entre páginas (sem `X_ControllerStatus`, sem `UNSUBSCRIBE`).
- `companion_step.py [--reply] [--download] [--duration N]`: galeria com o botão da câmera; `--reply` responde ao `CaptureStartToML` como o app oficial. Recusa fora do modo Photo e bipa quando é hora de apertar.
- `renew_step.py`: renovação da assinatura e expiração.
- `preview_after_ml_step.py [--after-ml] [--stream high|bc_high] [--seconds N]`: preview na mesma sessão (opcionalmente após `changeToML` + `Browse`), medição de vazão por segundo (`first_15s_avg_kbps` vs `after_15s_avg_kbps`), com renovação e sem `UNSUBSCRIBE`.
- `net_monitor.py [--minutes N]`: só leitura; a cada 2 s registra rede visível, PC conectado, ping, porta 7676 e `/smp_2_`, para separar os tipos de queda.

### No app

- `StockCameraController` (em `link/`) é dono da conexão com a câmera no firmware original: rede, sessão única renovada, galeria, estado em camadas e modo detectado pela rede ou pelas portas. `StockCameraScreen` só observa.
- `StockClient` só envia o que está nos enums `StockQuery` e `StockSessionAction`; `changeToML`/`changeToRVF` vão uma vez por sessão.
- Galeria sem fio: lista todos os arquivos (uma página de 100), miniaturas e downloads um de cada vez, tique de "já salvo" (compara com `PhoneItem.savedKey`, que ignora maiúsculas e o " (1)" do Android) e não baixa duas vezes. **Validada no tablet em 2026-11-12 e 2026-11-14.**
- Foto OSC: `OscClient` (lista `OscCommand`), ligada à tela da câmera fora de `EXPERIMENTAL`. Validada no tablet.
- Preview ao vivo: atrás de `EXPERIMENTAL`. Funciona no tablet; com `WIFI_MODE_FULL_LOW_LATENCY` chegam 15 quadros/s sem fila, mas a vazão caiu depois de 15 s num teste.
- O app solta a rede da câmera 5 min depois de sair da tela; "Desconectar" avisa que a câmera vai desligar o "Connect to iOS".

### Próximos passos

1. **Modo companheiro no app:** depois do `X_ControllerStatus` com `Start`, reler a galeria até a foto nova aparecer e baixar o original em duas lentes. Testar antes pelo PC com `companion_step.py --reply --download`, ajustado para reler a lista após o `Start`.
2. **Preview depois da galeria na mesma sessão** (`changeToML` → `changeToRVF`): não testado; testar pelo PC antes de liberar o preview de `EXPERIMENTAL`.
3. **Preview longo:** medir se a queda de vazão após ~15 s se repete com a sessão única.
4. **Aviso de desligamento automático** (15 min sem uso físico) e reconexão quando a câmera desliga a rede: o app deve pedir para reativar o menu, não tentar sozinho.
5. Pendências M2: importação por leitor de cartão OTG, cancelamento de importação, confirmar foto e vídeo exportados como 360 no Google Photos/YouTube, OPAI em cenas sem pessoas, outro Android.
6. Distribuição: acessibilidade, textos em português, permissões, CI, licença e APK de release assinado fora do repositório.

### Avaliação do estágio e direção do produto

- **Já entrega valor:** status da câmera; galeria sem fio com download e tique de "já salvo"; foto remota OSC já costurada; importação de fotos/vídeos, stitch local com calibração R210, exportação GPano/360 e compartilhamento. A câmera permanece no firmware original. Costura comparável ao ActionDirector em cenas a mais de ~1,5 m; paralaxe em objetos próximos é limite óptico.
- **Ainda experimental:** preview ao vivo; modo companheiro; recursos avançados de vídeo e estabilização. `vrot` do R210 não traz yaw nas amostras analisadas; não prometer FlowState.
- **Limites do hardware testado:** o tablet não decodifica HEVC 4K; 2560x1280@30 é o alvo confiável conhecido.
- **Sem controle remoto de vídeo validado.** Não testar gravação remota nem reativar `Shot` sem hipótese clara, preparação, aprovação específica e plano de recuperação.
- **Evitar por enquanto:** firmware modificado, escrita no cartão, IA de rastreamento, HDR/bracketing não testado, streaming para OBS e controles remotos presumidos. A câmera é única e a prioridade é preservá-la.

### Correções a este arquivo

- Seção 3.1: no R210, o `opax` do MP4 tem 164 bytes (4 de versão em big-endian + 160 de `double` little-endian). Na foto, o deslocamento da tag `0x0012` é relativo ao MakerNote. Campos [5,6] são raios, [7..12] afins, [13..15] `DiffX/DiffY/DiffRoll`.
- Seção 3.2: no `vrot` do R210 há uma amostra por quadro, a primeira coluna é sempre 0 (sem guinada) e os ângulos dão a volta. O `00VR` ao vivo **não apareceu** no stream `livestream_high.avi`; segue sem confirmação.
- Seção 1, item 1: vídeo do R210 é sempre HEVC.

---

## 1. Decisões de Produto e Arquitetura

1. **Câmeras:**
   - **Samsung Gear 360 (2017, SM-R210), a câmera do projeto:** Firmware `R210GLU0ARB2`, sensor Samsung S5K2M8SX (2× 8.4MP, fotos 5792×2896 / 5472×2736, vídeos até 4096×2048@24, RAW 10-bit GRBG).
   - **Samsung Gear 360 (2016, SM-C200):** sem garantia de teste. Firmware `C200GLU0AQK1`, sensor Sony IMX147 (2× 15MP, fotos 7776×3888, vídeos até 3840×1920@30, RAW 12-bit RGGB).

2. **Conexão:** somente firmware original, por UPnP/SOAP (`:7676` controle, `:7679` stream, `:9001` arquivos), pelo menu "Connect to iOS" da câmera. Resultados e lista de ações: `docs/PLANO.md`, seção 13. O instalador de firmware e o OTA do commit `6f27c5c` foram removidos do app.

3. **Base de Código:**
   - Evolução direta sobre `simoneluconi/Revive360` (GPLv3), enriquecida com a matemática óptica/calibração de fábrica de `greg-randall/gear360-raw` (GPLv3), referência de formato de `teccheck/Gear360App` (sem licença: não copiar código) e o cliente OSC de `arellaeast/gear360-revive` (MIT). Ver `NOTICE.md`.

---

## 2. Mapa Técnico dos 18 Repositórios Analisados

| Repositório / Fork | Papel no Projeto | O que Aproveitamos / Lições das Issues & PRs |
| :--- | :--- | :--- |
| **`simoneluconi/Revive360`** | Base principal (App Compose + `g360rd` C daemon) | Arquitetura de rede (`CameraNetwork`, `BleSession`, `CompanionWifi`), `LiveViewDecoder.kt` (HEVC TTTS), `SphereShader` (GLSL ES 3.0 multiband 3 níveis via mipmap), `DngWriter.kt` e adaptadores C200/R210. |
| **`greg-randall/gear360-raw`** | Calibração Óptica EEPROM + Comandos RTOS | Decodificação do `MakerNote 0x0012` (**OPAX**: 15 floats de fábrica — centro/afim por lente + polinômio **OCamCalib** Scaramuzza), `MakerNote 0x0013` (**OPAI**: polinômio de 5ª ordem para lens shading/vinheta), catálogo de 400 comandos `st cap` e limites de exposição. |
| **`teccheck/Gear360App`** | Parser Live Stream `TTTS` + Giroscópio `00VR` | `MediaExtractor.java` e `Extractor.kt` documentam os chunks `00VD` (vídeo), `00AU` (áudio) e **`00VR` (`VrotData`: yaw, pitch, roll em tempo real no stream)**. Issues #1/#2 destacam demanda por RTMP/Webcam e setup fácil. |
| **`arellaeast/gear360-revive`** | Cliente OSC (Open Spherical Camera) | `OscClient.kt` com fallback automático para as 3 variantes de `listFiles` (`camera.listFiles`, `camera.listImages`, `camera._listFiles`) da implementação semi-padrão da Samsung. |
| **`ultramango/gear360pano`** *(+ fork `morihofi`)* | Referência de geometria e metadados 360 | Templates `.pto` para C200/R210 e injeção de tags EXIF/GPano. Issues (#60–#72) provam que stitch de vídeo via extração de frames em disco falha por espaço/tempo — validando nossa decisão de stitch 100% GPU via `MediaCodec`. |
| **`ottokiksmaler/gear360_modding`** *(+ fork `niluss/gear360_gallery_mod`)* | Comandos `st cap capdtm`, `keyscan360` e WebGL | Tabela de `USERDATA` do DRIMe5 (`ISO 100`, `ISOAUTOMAX`, `ISONR OFF`, `LTNR OFF`). O fork `niluss` traz shader WebGL leve para preview de vídeo dual-fisheye sem stitch prévio. Issues #8, #12, #15 pedem uso carregando, shutter speed e live stream. |
| **`vitorio/gear360-2017-mods`** *(+ forks `hasenbalg`, `bluedskim`)* | Intervalômetro / Timelapse em alta resolução | Comportamento do modo OSC vs iOS/Android AP e scripts de timelapse contínuo desconectado. |
| **`ultramango/gear360reveng`** | Engenharia reversa de Firmware SLP e Rede | Formato do container `.bin` SLP (10 chunks: `uImage` kernels, `lzop` ext4 `rootfs`/`opt`, RTOS e swap/snapshot), portas `7676`/`7679`/`9001` e logs reais de handshake. |
| **`KieronQuinn/Gear360_OSS`** & **`sithgundam/Gear360_fw_updater`** | Hashes e Atualização Offline de Firmware | Hashes SHA-256 oficiais (`C200GLU0AQK1`, `R210GLU0ARB2`) e fluxo de update via SD card sem depender do servidor desligado `samsungimaging.com`. |
| **`bilde2910/stitch-gear360`** *(+ fork `tkalfaoglu`)* | Pipeline de áudio + Spatial Media | Preservação de trilha de áudio original e injeção de metadados `Spherical Video` (`st3d`/`svhd`) em MP4. |
| **`aubguillemette/gear360-to-orbit360`** | Átomos `moov/udta` em MP4 | Estrutura de boxes `udta` nos MP4 gerados pela Gear 360 (`opax`, `opai`, `vrot`). |
| **`zinziroge/gear360_view`** & **`MMR1221385/Gear360-Converter`** | Visualização esférica e automação | Referências históricas de projeção esférica e empacotamento. |
| **`Nackos/gear360-magic-camera`** | Conceitos de UI (Apenas referência visual) | Código-fonte analisado é um simulador/mockup frontend (sem implementação real de protocolo da câmera). |
| **`GRBraga/Gear360`**, **`kleberkg/gear360`**, **`fjedfjo/Gear360Connect`** | Repositórios vazios / placeholders | Sem código aplicável. |

---

## 3. Especificações Técnicas Fundamentais (Referência Rápida)

### 3.1 Calibração Óptica de Fábrica (OPAX / OPAI) e Modelo OCamCalib
Cada unidade física da Gear 360 possui calibração de fábrica gravada na EEPROM e copiada em **todas as fotos** (`MakerNote 0x0012` e `0x0013`) e **todos os vídeos MP4** (`moov/udta/opax` e `opai`):
- **SM-R210 (`MakerNote 0x0012` — 160 bytes = 20 `float64` little-endian):**
  - `[0]`: Versão (`int32` = 2)
  - `[1..2]`: `LeftCenterX`, `LeftCenterY` (em escala de 2896 px)
  - `[3..4]`: `RightCenterX`, `RightCenterY`
  - `[5..6]`: `LeftRadius`, `RightRadius`
  - `[7..9]`: `LeftAffine` (`c`, `d`, `e`)
  - `[10..12]`: `RightAffine` (`c`, `d`, `e`)
  - `[13..15]`: `DiffX`, `DiffY`, `DiffRollAngle`
  - **Polinômio OCamCalib (`invpol` na escala 2048):**
    `[971.9375896974, 526.1058092068, -499.094003808, -645.9034011167, -336.1369527907, -65.8206694527]` onde $\theta = \text{atan}(z / \sqrt{x^2 + y^2}) \in [-\pi/2, 0.2]$.
- **SM-C200 (`MakerNote 0x0012` — 160 bytes = 40 `int32`):**
  - Blocos simétricos nos índices `8..20` (Lente 1) e `21..33` (Lente 2).
- **Lens Shading / Vinheta (`OPAI` — `MakerNote 0x0013`):**
  - Polinômio de 5ª ordem em $r$ normalizado ($r=1$ na borda do círculo):
    `c = [1.0, 0.325752, -2.37229, 12.7928, -20.9402, 12.1364]`.

### 3.2 Giroscópio e Estabilização "FlowState" (`vrot` / `00VR`)
- **Em arquivos MP4 (`moov/udta/vrot`):**
  - Header: `u32 size`, `"vrot"`, `u32 0`, `u32 count`
  - Amostras: `count × { s32 a*10, s32 10, s32 b*10, s32 10, s32 c*10, s32 10 }` (racionais big-endian para pitch, roll, yaw com precisão de $0.1^\circ$).
- **No Stream Ao Vivo `TTTS` (chunk `00VR`):**
  - No SM-R210 (`livestream_bc_high.avi`): `id (4B: 00VR)` + `size (4B BE: 32)` + 4 pares de `int32` (`num / den`, den=10: yaw=0, pitch, roll, aux), **sem os 8 bytes de timestamp** de `00VD`/`00AU`.

---

## 4. Roadmap de Implementação (Estilo Insta360) — histórico, substituído por `docs/PLANO.md`

```
1. [Calibração OPAX/OPAI + Giroscópio `vrot`] -> verify: Testes unitários de parser EXIF/MP4 (`opax`, `opai`, `vrot`) + compilação limpa.
2. [Live View 360° Interativo + Gyro `00VR`] -> verify: `LiveViewDecoder` extrai `00VR` e `LiveViewScreen` renderiza esfera 360° interativa (360 / Front / Rear / Little Planet) a 60fps.
3. [Conexão Híbrida + Atualizador de Firmware / SD Embutido (OTA & OTG)] -> verify: Testes unitários do `OscClient` + `FirmwareUpdater` (validação SHA-256, gravação SAF/OTG e upload OTA via Wi-Fi `/api/v1/debug/upload`).
4. [Player & Stitcher de Vídeo 360° GPU + FlowState (`vrot`)] -> verify: Reprodução de MP4 dual-fisheye em 360° tempo real com estabilização `vrot` e exportação GPU (`MediaCodec` -> GL -> `MediaMuxer`) com metadados Spherical V1/V2.
5. [Insta360 Studio: Reframe com Keyframes (9:16 / 16:9 / 1:1)] -> verify: Timeline de vídeo com interpolação suave de câmera (Yaw/Pitch/Roll/FOV) e exportação MP4 pronto para Reels/TikTok/YouTube.
```

---

## 5. Planejamento de Funções Insta360 em Código Aberto (Fase 2 — Evolução Contínua)

Mapeamento de funções consagradas da linha **Insta360 (X3/X4)** que possuem algoritmos/implementações em código aberto e se encaixam diretamente na nossa arquitetura (`GLES30` + `MediaCodec` + daemon `g360rd`):

| Função Insta360 | Base Open-Source / Algoritmo | Como Implementar no Gear360 Alive | Complexidade |
| :--- | :--- | :--- | :---: |
| **1. ViewFinder (Reframe pelo Giroscópio do Celular)** | Android `SensorManager` (`TYPE_GAME_ROTATION_VECTOR` -> Quarternions -> Euler `yaw/pitch/roll`) | No `VideoStudioScreen`, botão **"Gravar Movimento (ViewFinder)"**: enquanto o vídeo toca, o usuário aponta/gira o celular fisicamente no ar como se estivesse filmando a cena; o app amostra o sensor a 10–15 Hz e grava keyframes suavizados na `KeyframeTimeline`. | Baixa (Zero libs externas) |
| **2. Deep Track 360 (Rastreamento de Objeto/Pessoa por IA)** | **Google MediaPipe / ML Kit Object & Pose Detection** ou **OpenCV CSRT/KCF / ByteTrack** + projeção gnomônica | O usuário toca num alvo (pessoa, carro, pet) na esfera 360°. A cada $N$ frames, o app extrai um recorte retilíneo (256×256 via FBO) centrado na última posição `(yaw, pitch)`, roda o detector TFLite/MediaPipe, calcula o deslocamento angular $(\Delta\text{yaw}, \Delta\text{pitch}, \text{FOV})$ e gera keyframes automáticos mantendo o alvo sempre centralizado. | Média (LiteRT / MediaPipe) |
| **3. TimeShift (Hyperlapse + Speed Ramping)** | Interpolação de curva de tempo $\tau(t)$ em `MediaCodec` + *Frame Blending* (Motion Blur em FBO acumulador GLSL) | Adicionar propriedade `speedMultiplier` (`0.25x` a `16x`) aos `Keyframe`s. No `VideoStitcher`, reescalar `presentationTimeUs` e, em trechos acelerados (`>2x`), acumular múltiplos frames decodificados num FBO com pesos exponenciais para criar *motion blur* cinematográfico sem custo de CPU. | Baixa/Média (100% GPU/MediaCodec) |
| **4. Nadir Patch & Invisible Selfie Stick (Remoção de Tripé/Bastão)** | Inpainting radial polar em GLSL (`lat < -75°`) + Multi-band Laplacian Blending (`SphereShader` / `enblend`) | **Remoção de Bastão:** O bastão reto alinhado entre as duas lentes cai na zona de sobreposição ($\theta \approx \pi/2$); ajustando o raio de corte (`blendStart`/`blendEnd`) assimetricamente no equador inferior ($\text{lat} < -45^\circ$), o bastão desaparece na costura. **Nadir Patch:** Opção para cobrir a base do tripé com espelhamento harmônico do chão ou logo/sticker circular customizável no shader. | Baixa (Apenas GLSL) |
| **5. PureShot HDR (Exposure Fusion) & Starlapse / Night Shot** | **Mertens Exposure Fusion** (contraste + saturação + exposição bem-exposta, sem precisar de tone-mapping complexo) + `st cap` bracketing (`greg-randall/gear360-raw`) | **HDR / PureShot:** O daemon `g360rd` dispara uma sequência rápida de 3 ou 5 fotos (ou DNG RAW 10/12-bit) variando o shutter/EV via `st cap capdtm` (`ISO 100` fixo) e o celular funde em GPU pelo algoritmo de Mertens (pirâmide Laplaciana). **Starlapse:** Modo intervalômetro com exposição longa + empilhamento *Max-Light* (`max(frame_t, acc)`) em GLSL para rastros de estrelas. | Média (GLSL + `g360rd` script) |
| **6. GPS Stats Dashboard (Telemetria HUD no Vídeo)** | `LocationManager` / FusedLocation + GPX/FIT parser + Canvas/OpenGL Overlay Texture | Durante a gravação pelo app (ou importando um arquivo `.gpx` de smartwatch/Strava sincronizado pelo timestamp do vídeo), renderizar velocímetro, altimetria, força G (derivada do próprio `vrot` da câmera!) e mini-mapa de trajeto numa textura RGBA sobreposta no `VideoStitcher`. | Baixa |
| **7. Me Mode / Auto-Frame (Enquadramento Automático por Saliência)** | MediaPipe Selfie/Face Detector em projeção dual-hemisfério | Modo onde a câmera foca automaticamente em quem está segurando o bastão (ou detecta os rostos mais ativos na esfera 360°) e gera cortes automáticos prontos para Reels/Shorts sem edição manual. | Média |
| **8. Live Stream 360° / Modo Webcam OBS (RTMP / RTSP)** | `LiveViewDecoder` (`TTTS`) -> `OesSphereRenderer` -> `MediaCodec` H.264 -> Muxer **RTMP/RTSP** leve (`pedroSG94/RootEncoder` ou socket RTSP nativo) | Atende às issues mais votadas (`teccheck #1`, `gear360_modding #15`): transmite o sinal ao vivo já costurado em 360° (Equirectangular) ou Reframe 16:9 direto para YouTube Live, Twitch ou OBS Studio via Wi-Fi. | Média |

---

## 6. Convenções de Desenvolvimento neste Repositório

- **Stack Android:** Kotlin, Jetpack Compose, OpenGL ES 3.0 (`android.opengl.GLES30`), `MediaCodec` / `MediaMuxer` nativos (zero dependências pesadas de FFmpeg no APK).
- **Testes:** Todo parser binário (`opax`, `vrot`, `TTTS`, `OscClient`, interpolador de keyframes) deve ter teste unitário em `app/src/test/`.
- **Performance GPU:** Jamais decodificar vídeos salvando frames no armazenamento; sempre usar `SurfaceTexture` → FBO OpenGL ES 3.0 → `MediaCodec.createInputSurface()`.
