import { createRoot } from "react-dom/client";
import { CallPage } from "./CallPage";
import "./app.css";

function LoginPage() {
  const template = document.querySelector<HTMLTemplateElement>("#identity-providers");
  const providers = Array.from(template?.content.querySelectorAll("a") ?? []);
  const query = new URLSearchParams(window.location.search);
  return (
    <main className="layout login">
      <p className="brand">Bolna</p>
      <h1>Sign in</h1>
      <section className="panel" aria-label="Sign-in options">
        <p>Sign in to call or speak with the voice assistant.</p>
        {query.has("error") && <p role="alert">Sign-in could not be completed. Try again.</p>}
        {query.has("logout") && <p role="status">You have been signed out.</p>}
        {providers.length > 0
          ? <div className="sign-in-options">{providers.map(provider => (
              <a className="button primary" key={provider.href} href={provider.href}>
                Continue with {provider.textContent}
              </a>
            ))}</div>
          : <p role="status">Sign-in is unavailable until an identity provider is configured.</p>}
      </section>
    </main>
  );
}

const root = document.querySelector<HTMLElement>("#app");
if (!root) throw new Error("Missing Bolna app container");

createRoot(root).render(root.dataset.screen === "login" ? <LoginPage /> : (
  <CallPage
    displayName={root.dataset.displayName ?? ""}
    csrf={{
      header: root.dataset.csrfHeader ?? "",
      token: root.dataset.csrfToken ?? "",
      parameter: root.dataset.csrfParameter ?? ""
    }}
  />
));
