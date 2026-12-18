import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { vi } from "vitest";
import { ProxiedIntrospection } from "components";
import store from "store";

const scenarios = [
  { value: "active", description: "Valid RS256 token", expected: "active", as_called: true },
  { value: "expired", description: "Token expired an hour ago", expected: "inactive", as_called: false }
];

const jsonResponse = body => Promise.resolve({ ok: true, json: () => Promise.resolve(body) });

beforeEach(() => {
  store.foreignAccessToken = undefined;
  store.request = undefined;
  global.fetch = vi.fn(url => {
    if (url.endsWith("/mock-as/scenarios")) {
      return jsonResponse(scenarios);
    }
    if (url.endsWith("/foreign_token")) {
      return jsonResponse({
        result: { foreign_access_token: "header.payload.signature", scenario: "active" },
        request_url: "http://localhost:8079/oidc/api/mock-as/foreign_token"
      });
    }
    return jsonResponse({ result: { active: true }, request_url: "http://localhost:8080/oidc/introspect" });
  });
});

it("renders the scenarios and disables introspect without tokens", async () => {
  render(<ProxiedIntrospection />);
  expect(await screen.findByText(/Valid RS256 token/)).toBeInTheDocument();
  expect(screen.getByText("Introspect foreign token")).toBeDisabled();
  expect(screen.getByText("Introspect custom token")).toBeDisabled();
});

it("mints and introspects a foreign token", async () => {
  render(<ProxiedIntrospection />);
  fireEvent.click(screen.getByText("Mint foreign token"));
  await waitFor(() => expect(store.foreignAccessToken).toBe("header.payload.signature"));
  expect(JSON.parse(global.fetch.mock.calls.find(c => c[0].endsWith("/foreign_token"))[1].body))
    .toEqual({ scenario: "active" });

  fireEvent.click(screen.getByText("Introspect foreign token"));
  await waitFor(() => expect(store.request.result).toEqual({ active: true }));
  const introspectCall = global.fetch.mock.calls.find(c => c[0] === "/oidc/api/introspect");
  expect(JSON.parse(introspectCall[1].body).token).toBe("header.payload.signature");
});

it("introspects a custom token", async () => {
  render(<ProxiedIntrospection />);
  fireEvent.change(screen.getByPlaceholderText(/Paste an access token/), { target: { value: " custom.jwt.token " } });
  fireEvent.click(screen.getByText("Introspect custom token"));
  await waitFor(() => expect(global.fetch.mock.calls.some(c => c[0] === "/oidc/api/introspect")).toBe(true));
  const introspectCall = global.fetch.mock.calls.find(c => c[0] === "/oidc/api/introspect");
  expect(JSON.parse(introspectCall[1].body).token).toBe("custom.jwt.token");
});
