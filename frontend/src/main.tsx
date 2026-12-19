import "@fontsource-variable/sora";
import "@fontsource-variable/figtree";
import React from "react";
import { createRoot } from "react-dom/client";
import { HashRouter } from "react-router-dom";
import { StoreProvider } from "./store";
import { AuthProvider } from "./auth";
import App from "./App";
import "./index.css";
createRoot(document.getElementById("root")!).render(
  <React.StrictMode><AuthProvider><StoreProvider><HashRouter><App /></HashRouter></StoreProvider></AuthProvider></React.StrictMode>
);
