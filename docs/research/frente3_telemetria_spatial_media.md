# Frente 3 — Telemetria e Spatial Media (V1/V2)

Pesquisa técnica de apoio à validação de MP4s 360° exportados pelo **Gear360 Alive** e à evolução da estabilização além do `vrot` parcial do SM-R210.

---

## 1. Injeção Atual do `VideoStitcher.kt` vs. Especificação `google/spatial-media` (V1 e V2)

### O que o `VideoStitcher.kt` faz hoje
Ao exportar com `AspectPreset.EQUIRECT_360`, `VideoStitcher.injectSphericalVideoV1Uuid()` (linhas 311–378) insere uma caixa `uuid` ao final do `moov/trak` de vídeo (identificado por `mdia/minf/vmhd`, com fallback no primeiro `trak`), deslocando offsets `stco`/`co64` que apontem para além do ponto de inserção e atualizando os tamanhos de `trak` e `moov`:

- **UUID V1:** `ffcc8263-f855-4a93-8814-587a02521fdd` (idêntico ao RFC `google/spatial-media` V1; nota: o pedido da Frente 3 citou `...1fbd`, por isso o `SpatialMediaInspector` reconhece ambos).
- **XML RDF:** declara `Spherical=true`, `Stitched=true`, `StitchingSoftware=Gear360Alive` e `ProjectionType=equirectangular`.
- **Lacuna V1:** não grava `<GSpherical:StereoMode>none</GSpherical:StereoMode>` explicitamente (opcional para mono, mas útil em players legados).
- **Lacuna V2:** não injeta nenhuma caixa Spatial Media V2 (`st3d`, `sv3d` → `svhd` + `proj` → `prhd` + `equi`) dentro do `VisualSampleEntry` (`moov/trak/mdia/minf/stbl/stsd/<avc1|hvc1|hev1>`).
- **Risco estrutural na injeção:** `injectSphericalVideoV1Uuid()` reescreve `trak.size` e `moov.size` com `writeInt(...)` de 32 bits; se algum container usar tamanho estendido de 64 bits (`size == 1`), esses 4 bytes corromperiam o cabeçalho.

### Requisitos de YouTube e Google Photos (`google/spatial-media`)
- **V1 (`moov/trak/uuid`):** XML RDF sob `http://ns.google.com/videos/1.0/spherical/`. Aceito pelo YouTube e ferramentas antigas, mas tratado como legado por pipelines modernos (FFmpeg, Media3/ExoPlayer, Google Photos).
- **V2 (`VisualSampleEntry` dentro de `stsd`):**
  - **`st3d`** (13 bytes): `FullBox(0,0)` + `stereo_mode` (`0` = monoscópico, `1` = top-bottom, `2` = left-right).
  - **`sv3d`**: contêiner com:
    - **`svhd`**: `FullBox(0,0)` + string UTF-8 terminada em `\0` (`metadata_source`, ex.: `"Gear360Alive\0"`).
    - **`proj`**: contêiner com **`prhd`** (`FullBox(0,0)` + `yaw/pitch/roll` `int32` em ponto fixo 16.16) e **`equi`** (`FullBox(0,0)` + `projection_bounds_{top,bottom,left,right}` `uint32` em ponto fixo 0.32; `0` = quadro completo sem recorte).
- **Recomendação:** manter V1 + injetar V2 simultaneamente no `VisualSampleEntry` para compatibilidade máxima entre YouTube, Google Photos e players Android modernos.

---

## 2. Papel do `SpatialMediaInspector.kt` e Plano de Integração

O novo [`SpatialMediaInspector.kt`](../../app/src/main/java/com/simoneluconi/revive360/media/SpatialMediaInspector.kt) (Kotlin puro, sem dependências Android) entrega duas peças reutilizáveis:

1. **Auditoria segura de MP4 (`inspect(ByteArray)` / `inspect(File)`):**
   - Percorre `moov` via `RandomAccessFile` sem carregar `mdat` na RAM, com suporte a caixas de 32 bits, `size == 0` (até o fim do contêiner) e `size == 1` (64 bits), protegendo contra overflows e tamanhos corrompidos.
   - Verifica V1 (`moov/trak/uuid` + `Stitched>true` + `equirectangular`), V2 (`stsd` pulando 8 bytes de `FullBox` + 78 bytes do `VisualSampleEntry` até `st3d` e `sv3d -> proj -> equi`) e lista átomos filhos de `moov/udta` (`opax`, `opai`, `vrot`, `acgy`).
2. **Gerador V2 (`buildV2Boxes()`):**
   - Gera os bytes prontos de `st3d` + `sv3d` (`svhd`, `proj`, `prhd`, `equi`) para monoscópico equiretangular completo.
   - **Integração futura no `VideoStitcher.kt`:** ao injetar metadados após `muxer.stop()`, localizar a entrada visual em `moov/trak/mdia/minf/stbl/stsd`, anexar `buildV2Boxes()` ao final do `VisualSampleEntry`, atualizar os tamanhos encadeados (`avc1`/`hvc1`, `stsd`, `stbl`, `minf`, `mdia`, `trak`, `moov`) e ajustar `stco`/`co64` pelo mesmo mecanismo já usado na injeção V1 — além de usar `SpatialMediaInspector.inspect()` em testes pós-exportação.

---

## 3. Telemetria IMU, Yaw Ausente no `vrot` e Investigação de `acgy`

### Estado no SM-R210
Conforme validado em `CameraMetadata.kt` e `AGENTS.md`:
- `moov/udta/vrot` grava 1 amostra por quadro (3 pares racionais big-endian), **mas a primeira coluna (yaw) é sempre `0`** no SM-R210: isso permite nivelamento de horizonte (pitch/roll), não estabilização completa de guinada (yaw / FlowState completo).
- No stream ao vivo (`livestream_high.avi`), o chunk `00VR` não apareceu nos testes reais.
- O átomo `moov/udta/acgy` existe nos MP4s da Gear 360 junto de `vrot`, mas sua codificação binária no SM-R210 ainda não foi validada com amostras reais no projeto.

### Referências da Comunidade (`gyroflow`, `telemetry-parser`, `stitch-stab-360`)
- **`AdrianEddy/telemetry-parser`:** biblioteca Rust usada pelo Gyroflow para extrair IMU de GoPro, Sony, Insta360, DJI e Betaflight, porém **sem suporte nativo a Samsung Gear 360 (`vrot` / `acgy`)**. Para alimentar pipelines compatíveis com Gyroflow, scripts comunitários costumam extrair `moov/udta` para CSV/gcsv.
- **`gyroflow/gyroflow`:** combina IMU de alta frequência com **análise óptica (optical flow / tracking de features OpenCV/AKAZE e GMFlow)** para sincronizar vídeo-giroscópio, estabilizar trechos sem IMU e aplicar *Horizon Lock* + suavização independente por eixo (yaw, pitch, roll). Tem limitação histórica para estabilizar vídeo equiretangular já costurado diretamente.
- **`nastasache/stitch-stab-360`:** suíte específica para dual-fisheye (incluindo Gear 360) que combina calibração/alinhamento visual via OpenCV, cascatas de estabilização (IMU / Kopf / VidSTAB) e injeção espacial para YouTube VR / Street View.

### Próximos Passos Práticos (Offline)
1. **Estimação visual de yaw (sem depender de IMU completo):** estimar rotação incremental $\Delta\psi$ entre quadros consecutivos no domínio esférico/equiretangular (por fluxo óptico esparso ou correlação de fase horizontal na faixa equatorial) e aplicar filtro passa-alta na trajetória de yaw acumulada, preservando panorâmicas intencionais enquanto remove jitter.
2. **Inspeção segura de `acgy`:** usar `SpatialMediaInspector.inspectAcgy()` fora do git sobre amostras reais **sem pessoas** em `100PHOTO/` (ex.: vídeos futuros controlados de calibração com movimentos conhecidos de pitch, roll e yaw) para confirmar taxa de amostragem, escala e se `acgy` traz os 3 eixos brutos do giroscópio/acelerômetro que faltam ao `vrot`.
