import Anthropic from '@anthropic-ai/sdk';
import { zodOutputFormat } from '@anthropic-ai/sdk/helpers/zod';
import { config } from '../config.js';

export class LlmError extends Error {
  constructor(message, { status = 502, code = 'llm_error' } = {}) {
    super(message);
    this.name = 'LlmError';
    this.status = status;
    this.code = code;
  }
}

// Sem argumentos: o SDK lê ANTHROPIC_API_KEY (ou o login feito com `ant auth login`).
let client = null;
const getClient = () => (client ??= new Anthropic());
/** Só para testes: injeta um cliente falso. */
export const useClient = (fake) => {
  client = fake;
};

// Se o classificador de segurança recusar um pedido inofensivo por engano, a API refaz a
// chamada em outro modelo, no mesmo request. Só nos modelos que suportam esse recurso.
const FALLBACK_MODELS = new Set(['claude-opus-5-5', 'claude-opus-5', 'claude-sonnet-5-5', 'claude-fable-5-2', 'claude-fable-5-1']);

/**
 * Uma chamada ao Claude que devolve JSON validado contra um schema Zod.
 * (Fluxo controlado pelo código, não um agente: uma chamada, uma resposta estruturada.)
 */
export async function askStructured({ system, user, schema, maxTokens = 16000 }) {
  const format = zodOutputFormat(schema);
  let response;
  try {
    // create() e não parse(): assim o stop_reason é lido ANTES de interpretar o JSON, e uma
    // recusa vira uma mensagem clara em vez de um erro de parsing.
    response = await getClient().beta.messages.create({
      model: config.claudeModel,
      max_tokens: maxTokens,
      thinking: { type: 'adaptive' },
      output_config: { effort: 'medium', format },
      ...(FALLBACK_MODELS.has(config.claudeModel) ? { betas: ['server-side-fallback-2026-07-01'], fallbacks: 'default' } : {}),
      system,
      messages: [{ role: 'user', content: user }],
    });
  } catch (err) {
    throw translate(err);
  }

  if (response.stop_reason === 'refusal') {
    throw new LlmError('O Claude recusou esta solicitação. Tente reformular o pedido.', { status: 422, code: 'refusal' });
  }
  if (response.stop_reason === 'max_tokens') {
    throw new LlmError('A resposta do Claude foi cortada. Peça menos músicas e tente de novo.', { status: 502, code: 'truncated' });
  }
  const text = response.content
    .filter((block) => block.type === 'text')
    .map((block) => block.text)
    .join('');
  let data;
  try {
    data = format.parse(text); // JSON.parse + validação Zod
  } catch {
    throw new LlmError('O Claude não devolveu a resposta no formato esperado. Tente de novo.', { status: 502, code: 'bad_format' });
  }
  return {
    data,
    model: response.model,
    usage: { inputTokens: response.usage?.input_tokens ?? 0, outputTokens: response.usage?.output_tokens ?? 0 },
  };
}

function translate(err) {
  if (err instanceof LlmError) return err;
  if (err instanceof Anthropic.AuthenticationError || /could not resolve authentication/i.test(err?.message ?? '')) {
    return new LlmError('Credencial do Claude ausente ou inválida. Defina ANTHROPIC_API_KEY no .env (ou rode `ant auth login`) e reinicie o app.', {
      status: 503,
      code: 'llm_not_configured',
    });
  }
  if (err instanceof Anthropic.PermissionDeniedError) {
    return new LlmError(`Sua conta não tem acesso ao modelo ${config.claudeModel}. Troque CLAUDE_MODEL no .env.`, { status: 403, code: 'llm_forbidden' });
  }
  if (err instanceof Anthropic.NotFoundError) {
    return new LlmError(`Modelo não encontrado: ${config.claudeModel}. Confira CLAUDE_MODEL no .env.`, { status: 502, code: 'llm_model' });
  }
  if (err instanceof Anthropic.RateLimitError) {
    return new LlmError('Limite de uso da API do Claude atingido. Aguarde um pouco e tente de novo.', { status: 429, code: 'llm_rate_limit' });
  }
  if (err instanceof Anthropic.BadRequestError) {
    return new LlmError(`A API do Claude recusou o pedido: ${err.message}`, { status: 502, code: 'llm_bad_request' });
  }
  if (err instanceof Anthropic.APIConnectionError) {
    return new LlmError('Não consegui conectar à API do Claude. Verifique sua internet.', { status: 502, code: 'llm_connection' });
  }
  if (err instanceof Anthropic.APIError) {
    return new LlmError(`Erro da API do Claude (${err.status}): ${err.message}`, { status: 502 });
  }
  return new LlmError(`Falha ao interpretar a resposta do Claude: ${err?.message ?? err}`, { status: 502, code: 'bad_format' });
}
