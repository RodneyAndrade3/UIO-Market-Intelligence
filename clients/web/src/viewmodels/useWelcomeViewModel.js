import { researchPlan } from '../models/researchPlan.js';

export function useWelcomeViewModel() {
  return {
    title: 'Investiga tu próxima oportunidad en Quito.',
    description: 'Un espacio para entender el entorno de tu negocio, organizar evidencia y orientar tu estudio de mercado.',
    status: 'El espacio de estudios está en preparación.',
    steps: researchPlan,
  };
}
