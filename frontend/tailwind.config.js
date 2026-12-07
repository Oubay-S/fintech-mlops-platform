export default {
  content: ["./index.html", "./src/**/*.{ts,tsx}"],
  theme: { extend: {
    fontFamily: { sans: ['"Figtree Variable"', "system-ui", "sans-serif"], display: ['"Sora Variable"', "system-ui", "sans-serif"] },
    colors: { ivory: "#FBFBFC", mist: "#F2F3F7", hover: "#F2F3F7", ink: "#1B1E2E", ink2: "#4A4F63", mut: "#6A7085", line: "#E4E6EC", strong: "#D3D6E0", plum: "#5A4FB0", plumh: "#4A4090", tint: "#EEECF8", lilac: "#CFC8EE", mid: "#202645", midh: "#2C3360", ok: "#2E7D5B", warn: "#A76B1E", wine: "#B5424B" },
    borderRadius: { md: "10px", lg: "14px", xl: "16px", "2xl": "20px", "3xl": "24px" },
  } },
  plugins: [],
};
