package org.leotechs.whitelistdb.forge;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;

import java.util.function.Predicate;

final class PermissionCompat {
    private PermissionCompat() {}

    static Predicate<CommandSourceStack> gamemaster() {
        return Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER));
    }
}