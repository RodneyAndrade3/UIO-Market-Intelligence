import { useWelcomeViewModel } from '../viewmodels/useWelcomeViewModel.js';

export function WelcomeView() {
  const { title, description, status, steps } = useWelcomeViewModel();
  return (
    <main>
      <header><a className="brand" href="/" aria-label="UIO, inicio">UIO<span>Market Intelligence</span></a><span className="location">Quito, Ecuador</span></header>
      <section className="intro" aria-labelledby="welcome-title">
        <p className="eyebrow">De una idea a una decisión informada</p>
        <h1 id="welcome-title">{title}</h1>
        <p className="description">{description}</p>
        <p className="status">{status}</p>
      </section>
      <ol className="steps">{steps.map(step => (
        <li key={step.number}><span className="number">{step.number}</span><h2>{step.title}</h2><p>{step.detail}</p></li>
      ))}</ol>
      <footer>La evidencia orienta. Tú tomas la decisión.</footer>
    </main>
  );
}
