package com.cesarcosmico.framesort.command;

import com.cesarcosmico.framesort.config.CommandsConfig;
import com.cesarcosmico.framesort.text.Messages;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Builds the Brigadier roots from the features and their paths in {@code commands.yml}. Paths that share words
 * share literals, so {@code /plugin tag} and {@code /plugin trace} hang from one {@code plugin}.
 */
public final class CommandTree {

    private static final class Node {
        private final String name;
        private final Map<String, Node> children = new LinkedHashMap<>();
        private @Nullable CommandFeature feature;
        private BooleanSupplier available = () -> false;
        private Predicate<CommandSourceStack> permitted = source -> false;

        private Node(String name) {
            this.name = name;
        }

        private boolean usable(CommandSourceStack source) {
            return available.getAsBoolean() && permitted.test(source);
        }
    }

    private CommandTree() {
    }

    /**
     * Registers every enabled feature, also one whose condition is false now ({@link CommandsConfig#onlyWhen}): a
     * reload can make it true, and until then nobody sees or runs it.
     */
    public static List<LiteralCommandNode<CommandSourceStack>> build(List<CommandFeature> features,
                                                                     CommandsConfig config,
                                                                     Supplier<Messages> messages) {
        Map<String, Node> roots = new LinkedHashMap<>();
        for (CommandFeature feature : features) {
            CommandsConfig.Feature spec = config.feature(feature.id());
            if (spec == null || !spec.enabled()) {
                continue;
            }
            for (List<String> path : spec.paths()) {
                Node node = roots.computeIfAbsent(path.getFirst(), Node::new);
                for (String word : path.subList(1, path.size())) {
                    node = node.children.computeIfAbsent(word, Node::new);
                }
                node.feature = feature;
                String id = feature.id();
                String permission = spec.permission();
                node.available = () -> config.available(id);
                node.permitted = source -> allowed(source, permission);
            }
        }
        List<LiteralCommandNode<CommandSourceStack>> built = new ArrayList<>();
        for (Node root : roots.values()) {
            built.add(literal(root, "/" + root.name, messages).build());
        }
        return built;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> literal(Node node, String path,
                                                                      Supplier<Messages> messages) {
        LiteralArgumentBuilder<CommandSourceStack> builder = Commands.literal(node.name);
        List<Predicate<CommandSourceStack>> below = new ArrayList<>();
        collectUsable(node, below);
        builder.requires(source -> below.stream().anyMatch(usable -> usable.test(source)));
        if (node.feature != null) {
            attach(builder, node.feature, node, path, messages);
        }
        for (Node child : node.children.values()) {
            builder.then(literal(child, path + " " + child.name, messages));
        }
        return builder;
    }

    // A literal is visible to anyone allowed below it, so the feature's own command and arguments check it again.
    private static void attach(LiteralArgumentBuilder<CommandSourceStack> builder, CommandFeature feature, Node node,
                               String path, Supplier<Messages> messages) {
        LiteralArgumentBuilder<CommandSourceStack> own = Commands.literal(builder.getLiteral());
        feature.attach(own, path);
        Predicate<CommandSourceStack> requirement = own.getRequirement();
        Predicate<CommandSourceStack> gate = source -> node.usable(source) && requirement.test(source);
        Command<CommandSourceStack> command = own.getCommand();
        if (command != null) {
            builder.executes(context -> {
                CommandSourceStack source = context.getSource();
                if (gate.test(source)) {
                    return command.run(context);
                }
                // A Brigadier error thrown here shows only its first line, "See below for error", with nothing below.
                if (node.available.getAsBoolean() && !node.permitted.test(source)) {
                    source.getSender().sendMessage(messages.get().get("command.no-permission"));
                    return Command.SINGLE_SUCCESS;
                }
                throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherUnknownCommand().create();
            });
        }
        for (CommandNode<CommandSourceStack> argument : own.getArguments()) {
            builder.then(restrict(argument, gate));
        }
    }

    private static ArgumentBuilder<CommandSourceStack, ?> restrict(CommandNode<CommandSourceStack> node,
                                                                   Predicate<CommandSourceStack> allowed) {
        ArgumentBuilder<CommandSourceStack, ?> builder = node.createBuilder();
        builder.requires(allowed.and(node.getRequirement()));
        for (CommandNode<CommandSourceStack> child : node.getChildren()) {
            builder.then(child);
        }
        return builder;
    }

    private static void collectUsable(Node node, List<Predicate<CommandSourceStack>> into) {
        if (node.feature != null) {
            into.add(node::usable);
        }
        for (Node child : node.children.values()) {
            collectUsable(child, into);
        }
    }

    private static boolean allowed(CommandSourceStack source, String permission) {
        return permission.isBlank() || source.getSender().hasPermission(permission);
    }
}
