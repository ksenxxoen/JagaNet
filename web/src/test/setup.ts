import "@testing-library/jest-dom/vitest";
import { afterEach } from "vitest";
import { onLangChange } from "@/i18n";
import { rememberLang } from "@/i18n/site";
import { store } from "@/lib/storage";
import { appRoutersForTests, resetAppRoutersForTests } from "@/routes/router";
import { createSessionStore, installSession } from "@/store/session";

// Screen tests render the website: its session and language live in localStorage, as in entries/site.tsx.
// The mini app's tests install a memory store themselves (features/miniapp/__tests__).
installSession(createSessionStore(store));
onLangChange(rememberLang);

// TanStack Router can finish a load after a screen unmounts. Wait until those loads are idle
// while jsdom is still up, so React does not update after the test environment is torn down.
afterEach(async () => {
  const deadline = Date.now() + 2000;
  while (Date.now() < deadline && appRoutersForTests().some((router) => router.state.status !== "idle")) {
    await new Promise((resolve) => setTimeout(resolve, 10));
  }
  await Promise.resolve();
  resetAppRoutersForTests();
});
