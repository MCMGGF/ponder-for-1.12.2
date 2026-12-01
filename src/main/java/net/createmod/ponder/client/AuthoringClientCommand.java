package net.createmod.ponder.client;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;
import net.createmod.ponder.PonderBackportMod;
import net.createmod.ponder.authoring.AuthoringSettings;
import net.createmod.ponder.foundation.registration.RecordingSceneIndex;
import net.createmod.ponder.foundation.ui.sandbox.SandboxRecordings;
import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentTranslation;

public final class AuthoringClientCommand extends CommandBase {
    private final ClientProxy client;

    public AuthoringClientCommand(ClientProxy client) {
        this.client = client;
    }

    @Override public String getName() { return "pondereditor"; }
    @Override public String getUsage(ICommandSender sender) { return "/pondereditor [enable|disable|status|recordings check [sceneId]|recordings export <sceneId>|recordings export-all [sceneId ...]]"; }
    @Override public int getRequiredPermissionLevel() { return 0; }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        if (args.length > 0 && "recordings".equals(args[0])) {
            if (args.length < 2) throw new WrongUsageException(getUsage(sender));
            boolean export = switch (args[1]) {
                case "export-all" -> true;
                case "export" -> {
                    if (args.length != 3) throw new WrongUsageException(getUsage(sender));
                    yield true;
                }
                case "check" -> {
                    if (args.length > 3) throw new WrongUsageException(getUsage(sender));
                    yield false;
                }
                default -> throw new WrongUsageException(getUsage(sender));
            };
            authorRecordings(sender, args, export);
            return;
        }
        if (args.length == 1) {
            switch (args[0]) {
                case "enable": setEnabled(sender, true); return;
                case "disable": setEnabled(sender, false); return;
                case "status": sendStatus(sender); return;
                default: throw new WrongUsageException(getUsage(sender));
            }
        }
        if (args.length != 0) throw new WrongUsageException(getUsage(sender));

        Minecraft mc = Minecraft.getMinecraft();
        if (!mc.isSingleplayer() || mc.world == null || mc.player == null) {
            throw new CommandException("ponder.authoring.command.singleplayer");
        }
        if (!AuthoringSettings.isEnabled()) throw new CommandException("ponder.authoring.command.enable_first");
        ClientProxy.queueOpenEditorScreen();
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args,
        @Nullable BlockPos targetPos) {
        if (args.length == 1) return getListOfStringsMatchingLastWord(args, "enable", "disable", "status", "recordings");
        if (args.length == 2 && "recordings".equals(args[0])) return getListOfStringsMatchingLastWord(args, "export", "export-all", "check");
        if (args.length >= 3 && "recordings".equals(args[0]) && (args.length == 3 || "export-all".equals(args[1])))
            return getListOfStringsMatchingLastWord(args, RecordingSceneIndex.sceneIds());
        return Collections.emptyList();
    }

    private static void authorRecordings(ICommandSender sender, String[] args, boolean export) throws CommandException {
        var scenes = new java.util.ArrayList<ResourceLocation>();
        for (int i = 2; i < args.length; i++) {
            if (!args[i].matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) throw new CommandException("ponder.recordings.scene_id", args[i]);
            scenes.add(new ResourceLocation(args[i]));
        }
        Minecraft mc = Minecraft.getMinecraft();
        var catalog = RecordingSceneIndex.discover(mc.getResourceManager(), scenes);
        if ("export".equals(args[1])) {
            var scene = scenes.getFirst();
            var definitions = catalog.scenes().get(scene);
            if (definitions == null) throw new CommandException("ponder.recordings.no_demos", scene);
            sender.sendMessage(new TextComponentTranslation("ponder.recordings.exporting", scene));
            SandboxRecordings.export(scene, definitions).whenComplete((archive, failure) -> mc.addScheduledTask(() -> {
                if (failure == null) sender.sendMessage(new TextComponentTranslation("ponder.recordings.exported", archive));
                else {
                    PonderBackportMod.LOGGER.warn("Could not export GUI recordings for {}", scene, failure);
                    sender.sendMessage(new TextComponentTranslation("ponder.recordings.export_failed", scene));
                }
            }));
            return;
        }
        sender.sendMessage(new TextComponentTranslation("ponder.recordings.started", catalog.scenes().size()));
        SandboxRecordings.author(catalog, export, message -> mc.addScheduledTask(() ->
            sender.sendMessage(new TextComponentTranslation(message.key(), message.arguments()))))
            .whenComplete((unused, failure) -> {
                if (failure == null) return;
                PonderBackportMod.LOGGER.warn("Recording command failed", failure);
                mc.addScheduledTask(() -> sender.sendMessage(new TextComponentTranslation("ponder.recordings.error",
                    args[1], failure.getCause() == null ? failure.toString() : failure.getCause().toString())));
            });
    }

    private void setEnabled(ICommandSender sender, boolean enabled) throws CommandException {
        if (!enabled && !client.canDisableAuthoring()) {
            throw new CommandException("ponder.authoring.command.capture_active");
        }
        try {
            if (!client.changeAuthoring(enabled)) {
                throw new CommandException("ponder.authoring.command.reload_failed");
            }
        } catch (IOException failure) {
            PonderBackportMod.LOGGER.warn("Could not save the local visual authoring preference", failure);
            throw new CommandException("ponder.authoring.command.save_failed");
        }
        sendStatus(sender);
    }

    private static void sendStatus(ICommandSender sender) {
        String key = AuthoringSettings.isEnabled() ? "enabled" : "disabled";
        sender.sendMessage(new TextComponentTranslation("ponder.authoring.command." + key));
        if (AuthoringSettings.hasPendingChange()) {
            sender.sendMessage(new TextComponentTranslation("ponder.authoring.command.pending"));
        }
    }
}
