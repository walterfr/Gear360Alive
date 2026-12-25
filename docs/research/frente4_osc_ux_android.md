# Frente 4 — OSC Estendido & UX 360 Android

Pesquisa comparativa para evoluir com segurança o cliente OSC (`OscClient.kt`) e o visualizador 360 (`PanoramaView.kt`) sem alterar firmware original nem assumir suporte de hardware inexistente.

---

## 1. `OscClient.kt` vs `ricohapi/theta-client` (MIT)

### Estado atual em `OscClient.kt`
- `OscCommand` restringe o fio a 5 comandos já validados no SM-R210 (`docs/PLANO.md` §13): `camera.startSession`, `camera.closeSession`, `camera.getOptions`, `camera.takePicture`, `camera.getImage`.
- `shoot()` abre sessão, aguarda `settleMs` (2 s), envia `camera.takePicture` uma única vez, consulta `/osc/commands/status` até `done`, fecha a sessão em `finally` e baixa o JPEG (`SAM_*.JPG`) via `getImage()`.

### Padrões do `ricohapi/theta-client` (MIT, Kotlin/Android)
- Separa uma camada de API (`ThetaApi`, mapeando HTTP/JSON sobre `/osc/commands/execute` e `/osc/state`) de um repositório tipado (`ThetaRepository` com funções `suspend`):
  - **Listagem (`listFiles`):** parâmetros `fileType`, `startPosition` e `entryCount`, retornando `ThetaFiles` (`fileList` com `name`/`fileUrl`/`thumbnailUrl` + `totalEntries`).
  - **Metadados (`getMetadata`):** recebe `fileUrl` e devolve o par `(Exif, Xmp)` (ex.: `dateTime` e projeção 360).
  - **Opções (`setOptions` / `Options`):** configura `imageProcessing` / filtro (`HDR`) via objeto tipado antes do disparo.

### Diferença crítica do SM-R210 (OSC v1) e caminho seguro
- A THETA usa OSC v2.1 (`camera.listFiles`, comando proprietário `camera._getMetadata`). O SM-R210 expõe **OSC v1** (`camera.listImages`, `camera.getMetadata` sem prefixo `_`).
- No teste real do SM-R210 em 2026-11-07 (`docs/PLANO.md` §13), `camera.getOptions` retornou `hdr: true` e `hdrSupport: true` (booleano, não lista de strings `"off"`/`"hdr"`), e não expôs controles manuais de ISO/obturador/WB.
- **Plano de integração seguro após validação com sonda real (`tools/stock_probe/osc_extended_step.py`):**
  1. Rodar na câmera real (um comando por vez, com aprovação do dono): `--step list --send`, `--step metadata --send` e `--step hdr --send` (verificando o tipo exato de `hdr`/`hdrSupport` retornado e se `setOptions` aceita `"off"`/`"hdr"` ou booleano).
  2. Só após validação em hardware, ampliar `OscCommand` com `ListImages("camera.listImages")`, `GetMetadata("camera.getMetadata")` e `SetOptions("camera.setOptions")`.
  3. Em `OscClient.setHdr(...)`: abrir sessão (ou usar sessão ativa), consultar `camera.getOptions` com `["hdr", "hdrSupport"]`, validar contra allow-list estrita no cliente (apenas chave `"hdr"`, valor permitido em `hdrSupport`) e fechar a sessão sempre em `finally`.
  4. Nunca adicionar `camera.delete` nem `camera.reset` ao `OscCommand` sem confirmação explícita e separada.

---

## 2. `PanoramaView.kt` vs `SphericalGLSurfaceView` (Media3) & `MD360Player4Android`

### Estado atual em `PanoramaView.kt`
- Estende `GLSurfaceView` com OpenGL ES 3 (`RENDERMODE_WHEN_DIRTY`).
- `ScaleGestureDetector` ajusta `fov` dentro de `fovRange(projection)`: `20f..120f` para `RECTILINEAR` e `60f..320f` para `STEREOGRAPHIC`.
- `GestureDetector.SimpleOnGestureListener` implementa apenas `onScroll` (passo angular proporcional a `tan(min(fov, 120f) / 2) / height`, limitando `pitch` a `±89°` ou `±π/2`) e `onDoubleTap` (retorna para `home`, preservando `view.level`).
- Não há `onFling` / inércia ao soltar o dedo nem controle por sensores no `PanoramaView`.

### Comparação com as referências Android 360
| Aspecto | `PanoramaView.kt` atual | `SphericalGLSurfaceView` (AndroidX Media3) | `ashqal/MD360Player4Android` (`MDVRLibrary`) |
|---|---|---|---|
| **Inércia / Fling** | Ausente: para imediatamente ao soltar | `TouchTracker` dedicado; rotação contínua suave | `onFling` com desaceleração por atrito (`MDFlingConfig`) |
| **Limites de Pitch / Gimbal** | `pitch` limitado a `±89°` (`RECTILINEAR`) / `±90°` (`STEREOGRAPHIC`) | `TouchTracker` limita pitch a `±90°` (`MAX_PITCH_DEGREES`); fusão com matrizes/quaternions evita gimbal lock | Modos normal/VR com controle de eixos e projeção |
| **Pinch-to-FOV** | `fovRange` já bem calibrado por projeção; `!scale.isInProgress` evita salto de arraste | Foco em vídeo esférico; FOV geralmente fixo se não customizado | `pinchEnabled(true)` escalando FOV/câmera |
| **Sensores / Modo** | Somente toque | `OrientationListener` (`useSensorRotation`) combinando giroscópio + toque | `INTERACTIVE_MODE_TOUCH`, `MOTION` e `MOTION_WITH_TOUCH` |

### Melhorias recomendadas para UX 360 (incluindo tablets sem giroscópio)
1. **Inércia no `onFling` preservando economia de bateria:** adicionar `onFling(e1, e2, vx, vy)` no `GestureDetector` alimentando um `OverScroller` (ou decaimento exponencial por frame via `postOnAnimation`), chamando `requestRender()` apenas enquanto houver velocidade residual e mantendo `RENDERMODE_WHEN_DIRTY` em repouso.
2. **Pinch-to-FOV estável:** manter `fovRange` atual (`20..120°` e `60..320°`) e a guarda `!scale.isInProgress`, evitando saltos ao levantar um dos dois dedos (rastrear ponteiro ativo ou ignorar o primeiro `onScroll` pós-pinch).
3. **Fallback transparente para dispositivos sem giroscópio (ex.: tablet Lenovo TB361FU):**
   - Verificar `SensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)` / `TYPE_GYROSCOPE` antes de oferecer modos baseados em movimento (`MOTION` / ViewFinder).
   - Quando ausente, fixar o equivalente a `INTERACTIVE_MODE_TOUCH`, ocultar ou desabilitar com aviso claro controles de giroscópio (nunca falhar em silêncio) e compensar com **inércia suave + atalhos de câmera** (Frente, Trás, Little Planet, Reset `home`).
