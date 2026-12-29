import type { RecommendationTemplate } from '../../types';

export const RECOMMENDATION_SWITCH_FIELDS = [
  'topic_enabled',
  'prompt_enabled',
] as const;

export type RecommendationSwitchField = (typeof RECOMMENDATION_SWITCH_FIELDS)[number];

export type RecommendationSwitchState = Pick<RecommendationTemplate, RecommendationSwitchField>;

export function defaultRecommendationSwitches(): RecommendationSwitchState {
  return {
    topic_enabled: false,
    prompt_enabled: true,
  };
}

export function recommendationSwitchesFromTemplate(
  template: RecommendationTemplate | null | undefined,
): RecommendationSwitchState {
  const defaults = defaultRecommendationSwitches();
  if (!template) return defaults;
  return {
    topic_enabled: template.topic_enabled,
    prompt_enabled: template.prompt_enabled,
  };
}

export function enabledRecommendationSwitchFields(
  state: RecommendationSwitchState,
): RecommendationSwitchField[] {
  return RECOMMENDATION_SWITCH_FIELDS.filter((key) => state[key]);
}