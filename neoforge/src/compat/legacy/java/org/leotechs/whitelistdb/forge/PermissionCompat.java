package org.leotechs.whitelistdb.forge;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

import java.util.function.Predicate;

final class PermissionCompat {
    private PermissionCompat() {}

    static Predicate<CommandSourceStack> gamemaster() {
        return Commands.hasPermission(Commands.LEVEL_GAMEMASTERS);
    }
}