/** Light or dark, remembered in this browser; whether it is dark now. */
export function toggleTheme(): boolean {
  const dark = !document.documentElement.classList.contains("dark");
  document.documentElement.classList.toggle("dark", dark);
  localStorage.setItem("theme", dark ? "dark" : "light");
  return dark;
}

function cookie(name: string): string | undefined {
  return document.cookie.split("; ").find((c) => c.startsWith(name + "="))?.slice(name.length + 1);
}

/** Ends the session (Spring Security's POST /logout, with the CSRF token), then the login page. */
export async function logout(): Promise<void> {
  const token = cookie("XSRF-TOKEN");
  await fetch(`${window.location.origin}/logout`, {
    method: "POST",
    credentials: "include",
    headers: token ? { "X-XSRF-TOKEN": decodeURIComponent(token) } : {},
  }).catch(() => undefined);
  window.location.assign("/login");
}
