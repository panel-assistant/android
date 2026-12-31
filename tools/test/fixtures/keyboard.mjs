// Reaches a control the way a keyboard user does: by pressing Tab until it has focus.
// Safari's Tab skips buttons unless Option is held; both walk the same order.
export async function tabTo(page, control, presses = 80) {
  const tab = page.context().browser().browserType().name() === 'webkit' ? 'Alt+Tab' : 'Tab';
  for (let i = 0; i < presses; i++) {
    await page.keyboard.press(tab);
    if (await control.evaluate((element) => element === document.activeElement)) return;
  }
  throw new Error(`${presses} presses of Tab did not reach ${control}`);
}

// Lets the page draw: a browser takes focus from a hidden or disabled control only when it draws the next frame.
export const drawn = (page) => page.evaluate(() => new Promise((resolve) => {
  let frames = 4;
  const next = () => (frames-- ? requestAnimationFrame(next) : resolve());
  next();
}));
