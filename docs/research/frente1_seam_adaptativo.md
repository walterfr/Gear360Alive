# Frente 1 — Pesquisa de Costura Adaptativa (Seam Aligner)

## 1. Referências analisadas

- **`Schabo/orbis-reframe`** (App: `GPL-3.0-or-later`; biblioteca `lib/orbis-core/`: `MIT OR Apache-2.0`)
  - Implementa *depth-aware seam*: estima a distância de costura ao longo do caminho da emenda quadro a quadro e desloca/recorta a transição onde as duas lentes concordam melhor, evitando duplicação ou corte de objetos próximos ao anel de costura.
  - Combina o cálculo de costura com calibração de lente (modelo MEI) e matching de cor por clipe.
- **`drNoob13/fisheyeStitcher`** (`MIT`)
  - Baseado em *Rigid Moving Least Squares (RMLS)* (IEEE ICIP) aplicado originalmente à Samsung Gear 360.
  - Constrói grades de deformação local guiadas por pontos de correspondência e estima caminhos de corte na sobreposição para reduzir paralaxe e ghosting sem introduzir distorção global errática.
- **`AakashBhat1/panax-v2-360-video-stitcher`** (também `panox-v2-360-video-stitcher`; **sem licença explícita** no repositório raiz)
  - Pipeline GPU (CUDA/PyTorch/OpenCV) com refinamento de homografia e *adaptive seam blending* multibanda na sobreposição dual-fisheye.
  - Uso restrito a referência conceitual de alto nível; proibido copiar ou portar código por ausência de licença.
- **`MungoMeng/Panorama-OpticalFlow`** (`MIT`)
  - Pipeline em duas etapas: registro/correção cromática inicial seguido de síntese na região de sobreposição com fluxo óptico bidirecional assimétrico para mitigar paralaxe.

## 2. Compatibilidade de licença com Gear360 Alive (`GPL-3.0`)

- `orbis-reframe` (`GPL-3.0-or-later` / `MIT OR Apache-2.0`), `fisheyeStitcher` (`MIT`) e `Panorama-OpticalFlow` (`MIT`) têm licenças compatíveis com `GPL-3.0`.
- `panax-v2-360-video-stitcher` não declara licença explícita no repositório raiz (e incorpora terceiros); permanece apenas como referência conceitual.
- `SeamAligner.kt` foi escrito do zero em Kotlin puro, sem portar código de nenhum desses repositórios.

## 3. Como `SeamAligner` se integra ao `SphereShader` / `Stitcher.kt`

- No estado atual (`DualFisheye.kt` e `Stitcher.kt`), `SphereShader.rawSphereColor` calcula `mF = lensPoint(d, uCenters.xy, uvF, vF)` e `mB = lensPoint(uBackRot * d, uCenters.zw, uvB, vB)`, e mistura três bandas de frequência por mipmaps (`NARROW = 0.025`, `MID = 0.07`, `WIDE = 0.16`) guiadas por `t = mF - mB` e `overlap = mF + mB`.
- `SeamAligner` atua na CPU sobre faixas amostradas da região de sobreposição ao longo das bandas de elevação do anel de costura:
  1. `estimateShift` usa correlação cruzada normalizada de média zero (ZNCC) em `[-maxShift..maxShift]` com refinamento parabólico sub-pixel e retorna `(shiftPx, confidence)`.
  2. `estimateBandShifts` agrega todas as bandas com passadas de suavização 1-2-1 ponderadas por confiança e limitadas a `[-maxShift, maxShift]`, evitando saltos abruptos em faixas sem textura (céu/parede).
  3. `buildLookupTable` interpola linearmente os deslocamentos para uma LUT 1D uniforme.
- **Integração planejada no shader (atrás de `Features.EXPERIMENTAL` em `ui/Features.kt`):** enviar a LUT como `uniform float uSeamLut[N]` (ou textura 1D `sampler2D`) indexada pelo ângulo/elevação ao longo da emenda para compensar `uvB` na zona de sobreposição, mantendo custo constante de leitura em GPU por fragmento.
- **Critério de validação:** permanecerá atrás de `Features.EXPERIMENTAL = false` até validação em foto real sem pessoas (`100PHOTO/360_0303.JPG`), nunca usando `360_0297.MP4`.
