# Spotify Tracker para Android

App nativo (Kotlin + Jetpack Compose) que roda **100% no celular**, sem servidor. Ele guarda o que você ouve, mostra seus artistas, músicas, álbuns e hábitos mais ouvidos, e tem a **Lira**, uma assistente de IA que monta playlists por tema, sugere músicas novas pelo seu gosto e analisa o seu perfil. A Lira funciona com **um modelo aberto e grátis** (rodando **dentro do próprio celular**, offline; ou num servidor: Ollama no seu PC, Groq, OpenRouter) ou com o **Claude** (pago, com a sua chave).

É a versão de celular do app web da pasta acima (`../README.md`). As duas versões não compartilham dados.

> **Status:** o app compila, instala e abre no celular, e os testes automatizados passam (veja "O que foi e o que não foi verificado"). **Nunca foi executado contra o Spotify real, contra um servidor de modelo real (Ollama, Groq, OpenRouter ou Claude) nem com um arquivo de histórico real**, porque isso exige as suas credenciais, um servidor de modelo seu e o seu arquivo. A exceção é o **modelo dentro do celular**, que foi executado de verdade no aparelho (veja "Modelo no celular"). O primeiro login é o momento em que isso será conferido de verdade.

## O que ele faz

| Aba | O que tem |
|---|---|
| **Início** | Filtro de período (7 dias, 30 dias, 90 dias, 1 ano, Tudo), contadores (reproduções, tempo de escuta, músicas e artistas diferentes), gráfico por dia ou por mês, artistas e músicas mais ouvidos. |
| **Top** | Artistas, músicas ou álbuns, a partir do **seu histórico** (com filtro de período) ou do **Top do Spotify** (últimas 4 semanas, 6 meses, último ano; o Spotify não publica top de álbuns). |
| **Hábitos** | Gêneros (do seu top do Spotify e os que você mais tocou), em que horas e dias da semana escuta, e de que época são as músicas. |
| **Lira** | **Por tema** (você descreve e ela monta a playlist), **Descobrir** (músicas parecidas com o seu gosto que você ainda não ouviu) e **Análise** do perfil. |
| **Mais** | Histórico, **Importar histórico completo** e **Configurações**. |

- **Coleta em segundo plano**: a cada ~15 min o app guarda as últimas músicas tocadas. O Spotify só devolve as 50 mais recentes, então quanto mais o app roda, menos se perde. Ao abrir o app ele também atualiza se passaram mais de 5 minutos.
- **Histórico completo**: importe o "Histórico de streaming estendido" do Spotify (anos de escuta) em *Mais › Importar histórico completo*. Repetir a importação é seguro: o que já existe conta como duplicado. Se o arquivo for um `.zip` cortado no meio, os arquivos completos antes do corte ficam guardados e o app avisa; basta enviar o `.zip` de novo.
- **Nada é criado no Spotify sem você ver antes**: o assistente mostra uma prévia (você edita nome e descrição, tira faixas) e só cria a playlist depois de você tocar em **Criar no Spotify** e confirmar.

## O que você precisa

1. **Android 8.0 ou mais novo.**
2. **Conta Spotify Premium.** Apps em *Development Mode* só funcionam com o dono Premium.
3. **Um app no Spotify Dashboard** (grátis, leva uns 2 minutos):
   1. Entre em <https://developer.spotify.com/dashboard> e toque em *Create app* (marque *Web API*).
   2. Em **Redirect URIs**, cadastre exatamente: `spotifytracker://callback` (a tela de conexão do app tem um botão **Copiar** para isso).
   3. Copie o **Client ID**. Não use o *Client Secret*: o app usa PKCE e nunca precisa dele.
   4. Se o Spotify recusar o login, abra o app no painel, vá em *User Management* e adicione o e-mail da sua conta (limite de 5 usuários no Development Mode).
4. **Um modelo de IA para a Lira** (só ela precisa; o resto do app funciona sem). Escolha um:
   - **No próprio celular (grátis, offline, nada sai do aparelho).** O app baixa uma vez o **Qwen3 4B** (Qwen/Alibaba, licença Apache 2.0, 2,5 GB, em <https://huggingface.co/Qwen/Qwen3-4B-GGUF>) e o roda com o [llama.cpp](https://github.com/ggml-org/llama.cpp). Precisa de um celular **arm64** com instruções `dotprod` (praticamente todos de 2019 em diante), uns **2,5 GB livres** e de **4 GB ou mais de RAM livre** na hora de gerar. É bem mais lento e mais simples que um servidor: veja "Modelo no celular" abaixo.
   - **Ollama no seu PC (grátis, tudo fica na sua casa).** Instale o Ollama (<https://ollama.com>) e baixe um modelo, por exemplo `ollama pull qwen3:8b`. Por padrão o Ollama só atende o próprio PC; para o celular alcançá-lo ele precisa escutar na rede (variável de ambiente `OLLAMA_HOST=0.0.0.0`; veja a documentação do Ollama) e o firewall precisa liberar a porta `11434`. Celular e PC ficam na mesma rede Wi-Fi.
   - **Groq (grátis, sem cartão).** Crie uma chave em <https://console.groq.com>. O plano gratuito tem limites que variam por modelo e por conta: confira no painel deles. A lista de modelos muda; veja em <https://console.groq.com/docs/models>.
   - **OpenRouter.** Crie uma chave em <https://openrouter.ai/keys>. Modelos com final `:free` não cobram, mas têm limite de uso baixo. Confira as regras atuais no site.
   - **Claude (pago).** Uma chave da API da Anthropic em <https://console.anthropic.com> (Chaves de API). Cada pedido consome créditos da sua conta Anthropic. A assinatura do claude.ai não inclui a API.

   Qualquer servidor que fale o formato "OpenAI chat completions" serve (LM Studio, llama.cpp server, vLLM, etc.): basta o endereço e o nome do modelo.

## Primeiros passos no app

1. Abra o app. Na tela de conexão, cole o **Client ID** e toque em **Entrar pelo navegador** (recomendado; funciona também se você entra no Spotify com Google, Facebook ou Apple). **Entrar aqui no app** é para aparelhos sem navegador e só aceita e-mail e senha.
2. Se quiser só importar o histórico, toque em **Agora não: só quero importar meu histórico**. A coleta automática e o assistente precisam da conexão.
3. Para a Lira: *Mais › Configurações › Lira*.
   - **Modelo aberto (grátis)**, a opção que já vem marcada: toque num atalho (Ollama no PC, Groq ou OpenRouter), ajuste o endereço e o modelo, cole a chave se o serviço pedir (o Ollama não pede), toque em **Salvar** e depois em **Testar conexão**. O teste faz uma pergunta mínima e mostra a resposta, ou o motivo do erro.
   - **No celular (offline)**: toque em **Baixar (2,5 GB)** (o app avisa se você está em dados móveis; use Wi-Fi). O download aparece com progresso, **retoma de onde parou** se a conexão cair, e o arquivo só vale depois de conferir tamanho e SHA-256 contra os valores publicados. Se você já tem o arquivo `.gguf` (por exemplo copiado do computador), use **Usar um arquivo**. Depois toque em **Testar conexão**: o primeiro teste demora mais porque o modelo é carregado na memória.
   - **Claude (pago)**: cole a chave em **Cole sua chave da API** e toque em **Salvar chave**. O modelo padrão é `claude-opus-5-5`; há atalhos para `claude-sonnet-5-5` e `claude-haiku-5-5`.
   - Digite as chaves **só no app**. Elas nunca ficam no código nem no APK.

   Modelos pequenos erram mais: se a Lira devolver algo fora do formato, o app avisa e sugere um modelo maior. O app sempre confere cada música no Spotify antes de pôr na playlist.

## Compilar e instalar

Requisitos: JDK 17 e o Android SDK (plataforma 35), mais, para o **modelo no celular**, o **NDK 28.2.13676358** e o **CMake 3.22.1** (SDK Manager › SDK Tools). Na primeira compilação o llama.cpp é compilado junto (uns 3,5 min; as seguintes reaproveitam). Só se gera código para `arm64-v8a`. Veja `app/src/main/cpp/README.md` para a origem do llama.cpp.

```powershell
cd android
.\gradlew.bat assembleRelease
```

O APK sai em `app/outputs/apk/release/app-release.apk` dentro da pasta de build (ou onde o `build.dir` do `local.properties` apontar). Ele é assinado com a chave de debug, o que basta para instalar no seu próprio aparelho. Com o celular conectado por USB e a depuração USB ligada:

```powershell
adb install -r app-release.apk
```

**Xiaomi, Redmi e POCO (HyperOS/MIUI):** a instalação por USB é bloqueada (`INSTALL_FAILED_USER_RESTRICTED`) enquanto a opção **Instalar via USB** (nas *Opções do desenvolvedor*) estiver desligada. Para o `adb` conseguir tocar na tela, para testes, é preciso também **Depuração USB (configurações de segurança)**.

O build de **debug** usa outro pacote (`app.spotifytracker.debug`) e convive com o de uso diário sem tocar nos dados dele.

**Conexão sem criptografia (`http://`) só para a sua rede local.** O servidor de modelo no seu PC costuma falar `http`. O Android só deixa ligar ou desligar isso para o app inteiro (não dá para listar faixas de IP no manifesto), então o app permite `http` e **recusa em código** qualquer endereço que não seja de rede local (`localhost`, `10.x`, `172.16–31.x`, `192.168.x`, `169.254.x`, `100.64–127.x` do Tailscale, `.local`, `.lan`, `.ts.net` e nomes sem ponto). Endereço público (Groq, OpenRouter) precisa de `https://`, ou o app não envia nada. As chamadas ao Spotify e ao Claude são sempre `https`.

## Testes

```powershell
.\gradlew.bat testDebugUnitTest          # rápidos, na JVM do computador
.\gradlew.bat connectedDebugAndroidTest  # no aparelho ou emulador: SQLite, Keystore e o SDK do Claude de verdade
```

Os testes nunca usam o Spotify nem o Claude de verdade: usam servidores falsos.

`ModelOnDeviceTest` roda o modelo de verdade (llama.cpp) no aparelho. Os dois primeiros testes dele não precisam do modelo; os demais são **pulados** se o arquivo não estiver em `files/models/` do app de debug. Para rodá-los: copie `Qwen3-4B-Q4_K_M.gguf` para lá (`adb push` para `/data/local/tmp` e, de lá, `run-as app.spotifytracker.debug cp`; o `adb shell` com redirecionamento de arquivo no Windows corta o arquivo no primeiro byte `0x1A`) e use `adb shell am instrument -w -e class app.tracker.ModelOnDeviceTest app.spotifytracker.debug.test/androidx.test.runner.AndroidJUnitRunner`. A velocidade sai no logcat com a etiqueta `ModelOnDeviceTest`. Leva mais de 10 minutos e esquenta o aparelho: deixe-o parado.

### O que foi e o que não foi verificado

| | Situação |
|---|---|
| Testes unitários (JVM) | 170 de 170 passam (inclui o cliente de modelo aberto, a gramática JSON, o `LocalLlm` com um motor falso, o download do modelo com retomada e conferência de SHA-256, e a troca de provedor). |
| Testes no aparelho (Xiaomi, Android 16, arm64) | 47 de 47 passam: banco SQLite real, cofre cifrado do Android (Keystore), importação de histórico, sincronização, estatísticas, login com Spotify falso, o SDK oficial da Anthropic e o cliente de modelo aberto (por `http://127.0.0.1`, como um Ollama) falando com servidores falsos no próprio aparelho. |
| Modelo no celular (llama.cpp + Qwen3 4B) | Compila para arm64, carrega no aparelho e gera: 6 testes de `ModelOnDeviceTest` passam com o modelo real (resposta curta, playlist, análise do perfil, acentos/emoji, cancelamento, medição). As respostas passam pelos mesmos *parsers* do app. **Não verificados:** a tela de Configurações do provedor "No celular" e o botão **Baixar** (o download pela rede, de ponta a ponta, só foi testado contra um servidor falso; o modelo foi copiado para o celular por cabo), a qualidade das respostas, e a velocidade da análise com o aparelho parado. |
| Telas | Início, Top, Hábitos, IA, Mais, Configurações, Importar e Histórico foram abertas no aparelho (estados vazios); o app não travou. Telas **com dados** ainda não foram vistas. A tela de Configurações com os provedores **Lira / No celular** ainda não foi aberta no aparelho. |
| Login no Spotify real | **Não testado** (exige o seu Client ID e a sua conta). |
| Chamadas ao Claude real | **Não testadas** (exigem a sua chave). O formato do pedido é conferido contra o servidor falso; a resposta real pode diferir. |
| Chamadas a Ollama, Groq ou OpenRouter reais | **Não testadas.** O cliente foi escrito a partir da documentação pública do formato "OpenAI chat completions" e testado contra servidores falsos que imitam respostas, erros e recusas de formato. Detalhes que variam por servidor (modelos disponíveis, limites, suporte a `json_schema`) só se confirmam no primeiro uso; o app tenta `json_schema`, recua para `json_object` e depois para texto puro, e lê a resposta de forma tolerante (cercas de markdown, bloco `<think>`, conversa em volta do JSON). |
| Arquivo de histórico real do Spotify | **Não testado.** Os nomes dos campos vêm do formato que conheço do Spotify; os testes usam arquivos gerados por mim. Se o seu arquivo for diferente, o app recusa com uma mensagem, sem gravar nada. |
| Login "dentro do app" (WebView) | **Não testado.** Google e Facebook costumam bloquear login dentro de apps. |
| Coleta em segundo plano por horas/dias | **Não observada.** Depende de o fabricante não suspender o app. |

## Modelo no celular (offline)

Como funciona: o app baixa o **Qwen3 4B** (`Qwen3-4B-Q4_K_M.gguf`, 2.497.280.256 bytes, SHA-256 `7485fe6f…34fdf5`, Apache 2.0) de `huggingface.co/Qwen/Qwen3-4B-GGUF` **só quando você toca em Baixar**, guarda em `files/models/` do app e o roda com o [llama.cpp](https://github.com/ggml-org/llama.cpp) (tag `b13151`, MIT) por uma ponte JNI própria (`app/src/main/cpp/tracker_llm.cpp`). Duas decisões deixam um modelo pequeno confiável:

- **Gramática**: o esquema JSON do app vira uma gramática GBNF (`JsonGrammar.kt`) e o motor só pode escrever JSON que respeita o esquema (campos certos, aspas, vírgulas). Sem isso um modelo de 4B erra o formato com frequência.
- **Sem raciocínio**: o bloco `<think>` do Qwen3 vai vazio, porque cada token custa segundos no celular.

O que foi **medido** num Xiaomi 2311DRK48G (Dimensity 8300, 11,6 GB de RAM, Android 16), 4 threads:

| Situação | Resultado |
|---|---|
| Carregar o modelo e responder uma palavra | 9 s no total |
| Gerar texto (sem raciocínio) | ~8 tokens/s com prompt curto; ~7 tokens/s com a gramática ligada |
| Ler o prompt | ~15 tokens/s |
| Playlist de 6 músicas (prompt de 474 tokens, 255 gerados) | 70 s |
| Memória do app durante a geração | ~2,5 GB (prompt curto). Cada 1.000 tokens de contexto somam ~140 MB (cálculo pelo tamanho do modelo, não medido) |
| Cancelar no meio | o motor para e continua utilizável (o teste exige menos de 10 s) |
| Acentos e emoji nos pedidos e nas respostas | atravessam a ponte sem corromper |

Duas coisas que **não** estão fechadas:

- **Uma análise de perfil** (prompt de 698 tokens, 1.048 gerados) levou **594 s** na única vez em que foi medida, a 1,8 tokens/s no prompt. O celular estava em uso (câmera e outros apps) e a medida não é representativa; **não foi repetida com o aparelho parado**. Uma estimativa honesta, sem repetir, é de alguns minutos com o celular parado, mais com ele ocupado.
- **A qualidade das músicas.** O formato é garantido pela gramática; **o conteúdo não**: um modelo de 4B inventa e erra mais que um servidor maior ou o Claude (numa playlist de "rock brasileiro dos anos 90" apareceu um grupo de rap). O app confere cada música no Spotify antes de pôr na playlist, o que corta as inventadas, mas não as que existem e não combinam com o tema.

Memória: o llama.cpp sabe reorganizar os pesos para ler o prompt mais rápido (29 contra 16 tokens/s), mas isso guarda uma cópia de ~2,3 GB que o Android não consegue recuperar (o app foi a 4,1 GB e o sistema começou a fechar apps em segundo plano). O app **não** reorganiza (`NativeLlamaEngine(repack = false)`); a geração tem a mesma velocidade nos dois casos. O modelo é descarregado da memória 1 minuto depois da última resposta.

## Onde ficam os seus dados

- **No celular**: histórico, estatísticas e análises ficam num banco SQLite privado do app. O Client ID e o modelo ficam nas preferências do app.
- **Cofre cifrado**: os tokens do Spotify e as chaves de IA (Claude e a do servidor de modelo, se houver) ficam cifrados com uma chave do **Android Keystore** (AES-256-GCM, não exportável) e **fora do backup** do Android. Nunca estão no código nem no APK.
- **O que sai do celular**: pedidos ao Spotify (`accounts.spotify.com`, `api.spotify.com`), o download do modelo se você tocar em Baixar (`huggingface.co`, uma vez) e, quando você usa a Lira, ao modelo que você escolheu: o seu PC (Ollama), o Groq, o OpenRouter ou o Claude (`api.anthropic.com`). Com o modelo **no celular**, nada do que você pede à Lira sai do aparelho. O modelo recebe um **resumo** do seu gosto (artistas e músicas mais ouvidos, gêneros, horários), nunca o histórico inteiro, e não recebe seu nome, e-mail, identificador da conta nem os tokens. **Em serviços de terceiros (Groq, OpenRouter), esse resumo passa pelos servidores deles**, sob a política de privacidade de cada um; só o Ollama no seu PC mantém tudo em casa.
- **Desinstalar o app apaga tudo.**

## Limites conhecidos

- O Spotify só entrega as **últimas 50** músicas por consulta. Se o celular ficar muito tempo sem coletar (sem internet, economia de bateria agressiva), o que passou disso se perde. Alguns fabricantes (Xiaomi, Huawei, Samsung) pausam apps em segundo plano: tire o app da economia de bateria.
- A coleta em segundo plano é do Android (WorkManager): o intervalo mínimo é 15 min e o sistema pode atrasar.
- Podcasts e audiolivros não entram.
- **Modelo no celular**: só arm64 com `dotprod`; ocupa 2,5 GB de armazenamento e ~2,5 GB de RAM (mais com prompts longos) enquanto gera, o que pode fazer o Android fechar apps em segundo plano; é lento (minutos por playlist) e esquenta e gasta bateria; mantenha o app aberto durante a geração e o download (o download retoma, a geração recomeça). Se o app for fechado pelo sistema no meio, a resposta se perde. Modelos de 4B erram mais fatos e gostos que um servidor maior.
- No histórico importado, capa, gênero e época só aparecem depois de o app consultar o Spotify, aos poucos: os artistas mais ouvidos vão primeiro.
- O assistente confere cada música no Spotify antes de pôr na playlist; sugestões que o Spotify não encontra ficam de fora, e a prévia mostra quantas não foram encontradas.
