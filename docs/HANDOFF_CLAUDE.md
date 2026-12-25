# Handoff para Claude — 2026-12-09

## Objetivo ativo

Melhorar conexão com a Gear 360 SM-R210 e modo companheiro. Pedido mais recente: ao tocar **Conectar** em **Connect to iOS**, conectar direto à rede salva da câmera sem listar redes; repetir para **Street View (OSC)**. Também corrigir o disparo do botão da câmera, que ainda espera a galeria carregar por completo.

## Estado do repositório

- Workspace: `X:\Android Projetos\Gear360 Alive`; branch `main`, sem commit novo.
- `main` está um commit atrás de `origin/main` (`c49c8c2`, documentação “Apoie o projeto”). Não sincronizar por reset nem descartar alterações locais.
- Alterações locais existentes: `CameraNetwork.kt`, `StockCameraController.kt`, `StockClient.kt`, `StockCameraScreen.kt`, `docs/PLANO.md`, `tools/stock_probe/companion_step.py`.
- Unit tests: 98 testes, 0 falhas, 1 ignorado (2026-12-05, com modo companheiro). Rodar de novo após as mudanças de 2026-12-09 (SSID, grade da galeria, log de tempo).
- A fonte está com `Features.EXPERIMENTAL=false`. APK debug instalado no tablet foi montado temporariamente com `EXPERIMENTAL=true` para habilitar o teste de companheiro/preview. Recompile e reinstale após restaurar `false` antes de distribuição.
- `git diff --check` passou antes desta documentação. Nenhum commit, push ou comando novo foi enviado à câmera.

## Alterações e resultados recentes

### Conexão direta às redes salvas

O app aprende SSID e BSSID de cada modo na primeira conexão (`AppSettings.setStockNetwork`, chaves por `StockMode`) e depois pede a rede exata (`setSsid` + `setBssid`). Sem nada salvo, usa o prefixo `Gear 360(`. Ler SSID/BSSID exige `ACCESS_FINE_LOCATION` (pedida no início) e `FLAG_INCLUDE_LOCATION_INFO` no callback; sem isso o Android esconde ambos e mostra o seletor sempre (teste de 2026-12-09). Nada de SSID fixo no código.

Referência: [Android Wi-Fi Request API](https://developer.android.com/develop/connectivity/wifi/wifi-bootstrap).

### Galeria e modo companheiro

- A galeria visual agora usa grid adaptativo lazy, cartões com miniatura, tamanho e estado salvo. O dono aprovou aparência.
- A grade lazy não corrigiu o bloqueio do disparo. Observação do dono: a câmera só dispara depois que o app carrega todas as fotos na galeria.
- Fluxo atual: `openMedia()` executa um `Browse` do contêiner 8 com 100 itens dentro de `mediaLane`; `onCaptureRequest()` também precisa dessa trava para responder `CaptureStartToML`. Assim, notificação que chega durante o Browse aguarda a listagem terminar. Miniaturas lazy reduzem downloads de thumbnails, mas não tornam o Browse inicial incremental.
- Cuidado: paginação/intercalação/concor­rência muda ordem ou argumentos enviados à câmera. Antes de testar sequência nova, revisar payload e risco, executar dry-run/self-test, pedir aprovação específica e testar uma vez. Não usar comando `Shot`; não enviar `UNSUBSCRIBE`.
- Após `Start`, o companheiro espera 8 s, lê o status (`X_GetSettingInformation` + `X_GetStorage`), espera 2 s e só então envia `changeToML` e o `Browse`; o PC validou dez capturas consecutivas em 2026-12-05. No tablet, 2026-12-08, duas fotos (`360_0345`, `360_0346`) foram encontradas e salvas; primeiro disparo precisou de três toques reportados pelo dono, segundo foi mais rápido. Os logs não distinguem os três toques físicos de NOTIFYs duplicados.
- Tempo de primeiro download é inconclusivo: dono estimou ~205 s; timestamps do app mostram 41,3 s entre descoberta e salvamento. Segundo foi 10,5 s. Foi adicionado log separando bytes, tempo de transferência e publicação no MediaStore; ainda não coletado em novo teste.

## Próximos passos sugeridos

1. Ler `AGENTS.md` e `docs/PLANO.md`, seção 13, antes de editar. Respeitar firmware original e lista permitida.
2. Validar no tablet os botões Conectar em iOS e OSC com senhas já salvas; anotar se Android ainda pede confirmação. Câmera e tablet só ficam conectados a um modo/rede por vez.
3. Investigar Browse incremental: verificar paginação e se é possível liberar `mediaLane` entre páginas sem perder consistência nem deixar a câmera em estado inválido. Evitar solução concorrente sem prova do protocolo.
4. Preparar self-test/prova local do caminho escolhido; registrar payload, risco e plano de recuperação. Pedir consentimento antes de qualquer novo comando/experimento na câmera. A autorização antiga de captura não aprova sequência protocolar diferente.
5. Instalar build atualizado e repetir disparo durante carregamento; coletar logs para discriminar tempo de Browse, download e publicação. Depois atualizar `docs/PLANO.md` e este handoff.
6. Conferir `Features.EXPERIMENTAL=false`, `git diff --check`, testes aplicáveis e build. Sem commit até pedido explícito.

## Regras de segurança essenciais

- Câmera única SM-R210, firmware original `R210GLU0ARB2_0.81`. Não escrever firmware/cartão; não usar `camera/` ou `install.sh`.
- Nunca enviar `X_SetFormat`, `X_SetReset`, `Shot`, `UNSUBSCRIBE` ou comandos fora da lista permitida em `AGENTS.md`.
- Captura, troca de modo e qualquer ação que altere estado exigem autorização específica. Novo comando: revisar argumentos, preparar dry-run + self-test, apresentar exatamente o que será enviado e risco, aguardar “Sim, enviar”, executar uma vez e registrar resultado em `docs/PLANO.md`.
- Originais não se alteram; apagar da câmera exige confirmação.
- Não registrar/publicar número de série, `OpaiData` identificador, amostras com criança ou imagens de pessoas.
- Tablet: Lenovo TB361FU, Android 16. Na rede da câmera, ADB sem fio indisponível; não tentar reconectar PC à rede enquanto for único cliente da câmera, pois a câmera pode desligar o AP.

## Referências

- Estado completo e testes: [`PLANO.md`](PLANO.md), seção 13.
- Instruções do projeto e protocolo: [`../AGENTS.md`](../AGENTS.md).
- Log do app no tablet: `adb -s <serial> shell run-as io.github.walterfr.gear360alive cat files/log/events.txt`.
- Lista SSID, ports, comportamento de sessão e allowlist ficam em `AGENTS.md`; não repetir aqui para evitar versões conflitantes.
