# Spotify Tracker

App local que acompanha o que você ouve no Spotify e usa o Claude para montar playlists, recomendar músicas e analisar o seu perfil.

- **Painel**: artistas, músicas, álbuns e gêneros mais ouvidos (por período), hábitos de horário, década e histórico.
- **Importar histórico**: traz para o painel os anos de reproduções do arquivo "Histórico de streaming estendido" que o Spotify entrega por e-mail (a API só devolve as últimas 50).
- **Playlist por tema**: você descreve ("treino pesado de manhã") e o Claude monta a playlist usando o seu gosto como guia.
- **Descobrir**: sugere músicas parecidas com o que você curte e que você ainda não ouviu.
- **Análise do perfil**: um retrato em texto do seu jeito de ouvir música.

Tudo roda na sua máquina. Os dados ficam num banco SQLite local (`data/`).

> **Versão de celular:** existe um app Android nativo (Kotlin) que faz o mesmo e roda 100% no aparelho, sem este servidor. Veja [`android/README.md`](android/README.md). As duas versões não compartilham dados.

> **Status:** os testes automatizados (35) passam e o fluxo completo foi ensaiado no navegador, mas com um Spotify e um Claude **simulados**. Ainda não foi executado contra as APIs reais, porque isso exige as suas credenciais. Se algo falhar no primeiro login, o problema mais provável é a configuração do app no dashboard do Spotify (veja abaixo).
>
> A importação do histórico foi testada com arquivos **gerados por mim** (inclusive um com 27 mil registros), seguindo o formato que conheço do Spotify. **Nunca foi testada com um arquivo real**: os nomes dos campos JSON não constam na página de suporte do Spotify. Se o seu arquivo for diferente, o app recusa com uma mensagem que lista os campos que encontrou, sem gravar nada (veja "Problemas comuns").

## Requisitos

- Node.js 24 ou mais novo (usa o `node:sqlite` embutido).
- Uma conta **Spotify Premium**. Desde fevereiro de 2026, apps em Development Mode só funcionam com o dono Premium.
- Acesso à API do Claude (chave em https://platform.claude.com).

## Configuração

### 1. Criar o app no Spotify

1. Entre em https://developer.spotify.com/dashboard e clique em **Create app**.
2. Em **Redirect URI**, cadastre exatamente:
   ```
   http://127.0.0.1:8888/callback
   ```
   O Spotify **não aceita `localhost`**; use o IP `127.0.0.1`. Se mudar a porta, mude aqui também.
3. Marque **Web API** e salve.
4. Copie o **Client ID**. Não é segredo: o login usa PKCE e o app não precisa do Client Secret.

Limites do Development Mode: até 5 usuários autorizados por Client ID e um app por desenvolvedor. Quem não for o dono precisa ser adicionado em *User Management* do app.

### 2. Configurar o `.env`

```powershell
Copy-Item .env.example .env
```

Abra o `.env` e preencha:

- `SPOTIFY_CLIENT_ID`: o Client ID do passo anterior.
- `ANTHROPIC_API_KEY`: sua chave do Claude. Alternativa: rodar `ant auth login` e deixar a variável vazia.

O `.env` está no `.gitignore`. Nunca coloque chaves em outro lugar do projeto.

### 3. Instalar e rodar

```powershell
npm install
npm start
```

Abra http://127.0.0.1:8888, clique em **Conectar com Spotify** e autorize. A primeira coleta começa sozinha.

Para testar: `npm test`.

## Variáveis de ambiente

| Variável | Padrão | Para quê |
| --- | --- | --- |
| `SPOTIFY_CLIENT_ID` | — | Obrigatória. Client ID do app no Spotify. |
| `SPOTIFY_REDIRECT_URI` | `http://127.0.0.1:8888/callback` | Deve bater com o cadastrado no dashboard. |
| `PORT` | `8888` | Porta local. |
| `ANTHROPIC_API_KEY` | — | Chave do Claude (ou use `ant auth login`). |
| `CLAUDE_MODEL` | `claude-opus-5-5` | Modelo das funções de IA. `claude-sonnet-5-5` gasta menos. |
| `SYNC_INTERVAL_MIN` | `15` | Intervalo da coleta automática (mínimo 5). |
| `DB_PATH` | `data/tracker.db` | Local do banco SQLite. |

## Como funciona

- **Coleta**: a cada 15 minutos o app busca as últimas músicas tocadas e grava no SQLite (sem duplicar). Uma vez por dia guarda também uma foto do seu top oficial do Spotify (4 semanas, 6 meses e 12 meses).
- **IA**: o app monta um resumo do seu gosto a partir do banco, pede ao Claude uma resposta estruturada e **confere cada música sugerida no Spotify** antes de mostrá-la. O que o Claude inventar e não existir é descartado.
- **Criação de playlist**: nada é criado na sua conta sem um clique seu. Você vê a prévia, desmarca o que não quiser, escolhe privada (padrão) ou pública e só então confirma.

## Importar o histórico completo

1. No Spotify, vá em **Conta > Privacidade** e use **Baixar seus dados**. Marque **Histórico de streaming estendido** (não o "Dados da conta", que cobre só 1 ano e não traz o identificador das músicas) e confirme pelo e-mail. O Spotify demora para preparar; pode levar dias.
2. Na aba **Importar**, escolha o `.zip` inteiro (ou os arquivos `Streaming_History_Audio_*.json` de dentro dele) ou solte-os na área tracejada. O arquivo é processado na sua máquina; nada sai dela.
3. O resumo mostra quantas reproduções entraram, quantas eram repetidas e quantas foram ignoradas, e por quê.

**O que entra e o que fica de fora**

- Só reproduções de **30 segundos ou mais**, como o próprio Spotify conta. Podcasts, audiolivros e arquivos locais (sem identificador de música) ficam de fora.
- **Pode importar de novo, ou em partes**: reproduções repetidas são ignoradas. Se o app já coletou uma reprodução pela API, a versão importada dela também é descartada (a comparação tolera pequenas diferenças de horário).
- No que veio da importação, o **tempo ouvido é o tempo real de reprodução** (`ms_played`). No que veio da API, é a duração da faixa, porque a API não informa quanto você ouviu. Então "tempo ouvido" mistura as duas medidas e a parte importada tende a ser menor.
- **Remover dados importados** (na própria aba) apaga só o que veio do arquivo. O que o app coletou continua.

**Identificação dos artistas e álbuns.** O arquivo traz só **nomes** e o URI da faixa; não traz id de artista, capa, ano nem gênero. Por isso o app guarda os nomes na hora (o painel já funciona) e vai identificar cada artista e álbum no Spotify aos poucos, a cada coleta: até **40 artistas e 30 álbuns por rodada**, começando pelos mais ouvidos. Conforme são identificados, aparecem gêneros, capas e década de lançamento. Com uma biblioteca grande isso leva várias rodadas (a coleta roda a cada 15 minutos); o botão **Atualizar** no topo acelera. O limite é de propósito, para não estourar a cota da API em Development Mode, que o Spotify não publica.

Artistas ou álbuns que o Spotify não reconhece (nome diferente, faixa removida do catálogo, algumas coletâneas) são tentados uma vez, marcados como "não encontrados" e continuam nos rankings pelo nome, só sem capa e gênero. Eles não ficam travando a fila.

## Limitações (importante)

- **Só as últimas 50 músicas são coletadas por vez.** A API do Spotify não entrega o histórico completo. O app precisa **ficar rodando** para não perder músicas; sem importação, o histórico começa no dia em que você o liga. O top oficial (4 semanas, 6 meses, 12 meses) está disponível desde o primeiro minuto. Para trazer o passado, use a importação (seção acima).
- **Não há "álbuns mais ouvidos" oficial.** O ranking de álbuns vem do seu histórico coletado.
- **Gêneros são por artista**, não por música: o Spotify não informa gênero de faixa.
- **A API do Spotify encolheu** para apps novos: sem recomendações, "artistas relacionados" e características de áudio. Por isso as recomendações vêm do Claude, validadas por busca. A busca devolve no máximo 10 resultados.
- **A qualidade das recomendações depende do que o Claude conhece.** Músicas muito recentes ou de nicho podem não ser encontradas.
- **Dados importados têm menos detalhe.** O arquivo do Spotify traz só o nome do artista da faixa, então o "artista do álbum" é o artista da faixa. Em coletâneas e álbuns com vários artistas, a identificação do álbum pode não bater e ele fica sem capa. Artistas com o mesmo nome (homônimos) podem ser juntados na importação até serem identificados.

## Custo da IA

Cada geração de playlist ou análise é uma chamada ao Claude (a tela mostra o modelo e os tokens usados). O padrão é `claude-opus-5-5`; para economizar, use `CLAUDE_MODEL=claude-sonnet-5-5`. A análise é guardada em cache e só chama o Claude de novo se você pedir ("Gerar de novo").

Para os modelos que suportam, o app ativa o *fallback* do lado do servidor da Anthropic (`server-side-fallback-2026-07-01`), que tenta um modelo alternativo se a resposta for recusada. Está em `src/llm/claude.js`.

## Segurança

- O servidor escuta **só em `127.0.0.1`** e rejeita cabeçalhos `Host` desconhecidos (contra DNS rebinding).
- Chamadas que alteram algo exigem `Content-Type: application/json` e `Origin` permitido, o que impede que outro site aberto no seu navegador dispare ações no app. A única exceção é o envio do histórico (`POST /api/import`), que também aceita `application/zip`; esse tipo também não passa por outro site sem uma pré-checagem (CORS) que o app nunca autoriza, e a verificação de `Origin` continua valendo.
- O zip é lido em memória, só os arquivos `Streaming_History_Audio_*.json` são abertos, cada um com limite de tamanho, e nenhum nome de arquivo do zip vira caminho em disco. O envio tem limite de 512 MB.
- Login por OAuth com PKCE e `state`; tokens ficam no banco local e são renovados sozinhos.
- Conteúdo vindo de fora (nomes de músicas, texto do Claude) entra na página como texto, nunca como HTML. CSP restritiva.
- O prompt trata o seu histórico como **dados, nunca como instruções** (um nome de música não consegue "mandar" no Claude).

## Estrutura

```
src/
  server.js, api.js, config.js, db.js, stats.js
  spotify/   auth (PKCE), client (retry/429), sync, search, playlists, enrich (identifica o importado)
  import/    history (lê o zip/JSON e grava), routes (upload, status, remover)
  llm/       claude (chamada + erros), taste (perfil), playlist, analysis
public/      interface (JS puro + Chart.js)
test/        node --test, com Spotify e Claude simulados
```

## Problemas comuns

- **"INVALID_CLIENT: Invalid redirect URI"**: a Redirect URI do dashboard não é exatamente a do `.env` (atenção a `127.0.0.1` x `localhost` e à porta).
- **Erro 403 logo após o login**: sua conta não é Premium ou não está em *User Management* do app.
- **Aviso "não configurado" na tela de IA (503)**: falta `ANTHROPIC_API_KEY` (ou `ant auth login`).
- **"Sem dados" ao usar Descobrir**: deixe o app coletar por algumas horas ou use a coleta manual (botão **Atualizar**).
- **"Não reconheci o formato" ao importar**: o app esperava registros com `ts` e `spotify_track_uri` e a mensagem lista os campos que encontrou. Se o seu arquivo é do "Histórico de streaming estendido" mas os nomes são outros, o formato mudou: me envie essa lista que o ajuste é pequeno (fica em `normalizeRow`, em `src/import/history.js`).
- **"Este é o histórico simples"**: você pediu "Dados da conta" (arquivos `StreamingHistory*.json`). Peça o "Histórico de streaming estendido".
- **Importei e não aparecem gêneros nem capas**: é a identificação gradual (acima). Clique em **Atualizar** algumas vezes; a aba Importar mostra quantos artistas e álbuns faltam.
