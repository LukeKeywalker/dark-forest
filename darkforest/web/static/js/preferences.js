const themeDialog = document.querySelector("#theme-dialog");
function applyPreference(name, value) {
  document.documentElement.dataset[name] = value;
  if (name === "theme") {
    const logo = `./logos/darkforest/${value}.png`;
    document.querySelector(".brand-logo").src = logo;
    document.querySelector('link[rel="icon"]').href = logo;
  }
}
for (const name of ["theme", "font"]) {
  const options = [...themeDialog.querySelectorAll(`input[name="${name}"]`)];
  const key = `darkforest.${name}`;
  let saved;
  try { saved = localStorage.getItem(key); } catch { /* Storage is optional. */ }
  const selected = options.find(option => option.value === saved) || options[0];
  selected.checked = true;
  applyPreference(name, selected.value);
}
document.querySelector("#theme-settings").onclick = () => {
  themeDialog.showModal();
  themeDialog.querySelector(":checked").focus();
};
themeDialog.addEventListener("change", event => {
  const { name, value } = event.target;
  if (name !== "theme" && name !== "font") return;
  applyPreference(name, value);
  try { localStorage.setItem(`darkforest.${name}`, value); } catch { /* Keep the session choice. */ }
  draw();
});

const glyphImages = new Map();
const gruvboxGlyphColors = {
  "gruv-light": ["282828", "665c54", "928374", "d5c4a1", "fbf1c7", "9d0006",
    "af3a03", "b57614", "79740e", "427b58", "076678", "8f3f71", "d79921"],
  "gruv-dark": ["282828", "504945", "928374", "bdae93", "ebdbb2", "fbf1c7",
    "fb4934", "fe8019", "fabd2f", "b8bb26", "8ec07c", "83a598", "d3869b"],
};
function rgb(hex) {
  return hex.match(/\w\w/g).map(channel => parseInt(channel, 16));
}
function themedGlyph(emoji, theme) {
  const key = theme + emoji;
  if (glyphImages.has(key)) return glyphImages.get(key);
  const canvas = document.createElement("canvas");
  canvas.width = canvas.height = 96;
  const ctx = canvas.getContext("2d");
  ctx.font = '80px "Apple Color Emoji", "Segoe UI Emoji", "Noto Color Emoji", sans-serif';
  ctx.textAlign = "center";
  ctx.textBaseline = "middle";
  ctx.fillText(emoji, 48, 48);
  const image = ctx.getImageData(0, 0, 96, 96);
  const pixels = image.data;
  const palette = gruvboxGlyphColors[theme]?.map(rgb);
  const foreground = rgb(getComputedStyle(document.documentElement).getPropertyValue("--text").trim().slice(1));
  for (let i = 0; i < pixels.length; i += 4) {
    if (!pixels[i + 3]) continue;
    const [r, g, b] = pixels.subarray(i, i + 3);
    let color = foreground;
    if (palette) {
      let best = Infinity;
      for (const candidate of palette) {
        const distance = (r - candidate[0]) ** 2 + (g - candidate[1]) ** 2 + (b - candidate[2]) ** 2;
        if (distance < best) {
          best = distance;
          color = candidate;
        }
      }
    } else {
      // Continuous opacity keeps the emoji's facial features and shading in one ink.
      const light = (.2126 * r + .7152 * g + .0722 * b) / 255;
      pixels[i + 3] *= .12 + .88 * light;
    }
    pixels.set(color, i);
  }
  ctx.putImageData(image, 0, 0);
  const url = canvas.toDataURL();
  glyphImages.set(key, url);
  return url;
}
