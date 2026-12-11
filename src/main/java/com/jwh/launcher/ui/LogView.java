package com.jwh.launcher.ui;

import com.jwh.launcher.LauncherApp;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

/**
 * 日志页：展示游戏输出日志（与主页共享同一块日志，启动游戏后在此查看）。
 * <p>
 * v1.0.76 起日志入口并入「设置」页的标签行，这里只负责提供内容块：
 * {@link #embedded()} 给设置页内嵌用（无整页底色、高度撑满），
 * {@link #root()} 保留整页版本，供可能的独立入口复用。
 */
public class LogView {

    private final LauncherApp app;

    public LogView(LauncherApp app) {
        this.app = app;
    }

    /** 整页版：带整页底色与外边距。 */
    public VBox root() {
        VBox box = buildContent(false);
        box.setPadding(new Insets(16));
        box.setStyle("-fx-background-color:" + Ui.BG + ";");
        return box;
    }

    /** 设置页「日志」标签内嵌版：不带整页底色，直接嵌进标签内容区。 */
    public VBox embedded() {
        return buildContent(true);
    }

    private VBox buildContent(boolean embedded) {
        VBox box = new VBox(10);

        HBox titleRow = new HBox(10);
        titleRow.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        Label t = new Label("游戏输出");
        t.setStyle("-fx-font-size:16px; -fx-font-weight:bold; -fx-text-fill:" + Ui.TEXT + ";");
        Button clear = new Button("清空日志");
        clear.setStyle("-fx-text-fill:" + Ui.TEXT + ";");
        clear.setOnAction(e -> app.gameLogSink.reset());
        titleRow.getChildren().addAll(t, clear);

        TextArea log = app.gameLog; // 共享日志区
        log.setEditable(false);
        log.setWrapText(true);
        log.setStyle("-fx-control-inner-background:" + Ui.BG_LIGHT + "; -fx-text-fill:" + Ui.TEXT + "; -fx-font-family:Consolas,monospace; -fx-font-size:13px;");
        if (embedded) {
            // 嵌在设置页标签里：给一个可读高度，窗口放大时继续跟随
            log.setPrefHeight(470);
            log.setMinHeight(380);
            log.setMaxHeight(Double.MAX_VALUE);
        }
        VBox.setVgrow(log, Priority.ALWAYS);

        Label hint = new Label("游戏启动后的输出会实时显示在这里；若启动无反应可在此查看报错信息。");
        hint.setStyle("-fx-text-fill:" + Ui.TEXT_DIM + "; -fx-font-size:12px;");
        hint.setWrapText(true);

        box.getChildren().addAll(titleRow, log, hint);
        return box;
    }
}
