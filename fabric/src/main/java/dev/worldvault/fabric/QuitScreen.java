package dev.worldvault.fabric;

/** Shown while Minecraft waits for transfers after the final disconnect. */
public final class QuitScreen extends TaskScreen {
    private boolean abandoned;
    public QuitScreen() { super("worldvault.finishing"); }
    public boolean abandoned() { return abandoned; }
    @Override protected void init() {
        button("worldvault.quit_now", width / 2 - 100, height - 30, 200, () -> abandoned = true);
    }
}
