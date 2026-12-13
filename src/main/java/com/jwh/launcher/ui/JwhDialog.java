package com.jwh.launcher.ui;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.stage.Window;

import java.util.List;

/**
 * 通用无装饰圆角弹窗：替代 JavaFX Alert，避免系统白色标题栏。
 * 深色/浅色随 Ui.DARK 自适应；面板圆角 16，场景透明，标题行自绘，按钮区右对齐。
 *
 * @param <R> 按钮返回值类型
 */
public class JwhDialog<R> {

    /** 弹窗按钮：文案、对应返回值、是否为取消/关闭动作。 */
    public record ButtonDef<R>(String label, R value, boolean cancelClose) {
    }

    private final Stage stage;
    private R result;

    public JwhDialog(String title, Node body, List<ButtonDef<R>> buttons) {
        // 与主界面紫黑主题同步：深紫渐变面板 + 粉色描边 + 粉色主按钮。
        // 不再使用旧的灰黑 #1b1f26，否则更新公告、权限确认等弹窗会和页面割裂。
        String bg = "linear-gradient(from 0% 0% to 100% 100%, #191122 0%, #22162d 55%, #2b1b39 100%)";
        String text = "#f6effa";
        String border = "rgba(217,130,194,0.26)";
        String btnBg = "rgba(255,255,255,0.07)";
        String btnHover = "rgba(217,130,194,0.16)";
        String primaryBg = "#d982c2";
        String primaryHover = "#e79bd4";
        String primaryText = "#211126";

        stage = new Stage(StageStyle.TRANSPARENT);

        javafx.scene.control.Label titleLabel = new javafx.scene.control.Label(title == null ? "" : title);
        titleLabel.setStyle("-fx-font-size:15px; -fx-font-weight:bold; -fx-text-fill:" + text + ";");

        // 标题前的小粉点：让弹窗标题行与主界面的粉色强调色一致。
        javafx.scene.layout.Region dot = new javafx.scene.layout.Region();
        dot.setPrefSize(7, 7);
        dot.setMinSize(7, 7);
        dot.setMaxSize(7, 7);
        dot.setStyle("-fx-background-color:#d982c2; -fx-background-radius:4;");

        HBox titleRow = new HBox(9, dot, titleLabel);
        titleRow.setAlignment(Pos.CENTER_LEFT);
        titleRow.setPadding(new Insets(18, 20, 0, 20));

        HBox btnRow = new HBox(10);
        btnRow.setAlignment(Pos.CENTER_RIGHT);
        // 最后一个「非取消」按钮视为主操作（确定 / 保存 / 现在更新），其余用次级样式。
        int primaryIndex = -1;
        for (int i = 0; i < buttons.size(); i++) {
            if (!buttons.get(i).cancelClose()) primaryIndex = i;
        }
        for (int i = 0; i < buttons.size(); i++) {
            ButtonDef<R> b = buttons.get(i);
            Button btn = new Button(b.label());
            boolean primary = i == primaryIndex;
            String normal = primary
                    ? "-fx-background-color:" + primaryBg + "; -fx-text-fill:" + primaryText
                    : "-fx-background-color:" + btnBg + "; -fx-text-fill:" + text;
            String hover = primary
                    ? "-fx-background-color:" + primaryHover + "; -fx-text-fill:" + primaryText
                    : "-fx-background-color:" + btnHover + "; -fx-text-fill:" + text;
            String rest = "; -fx-background-radius:9; -fx-padding:8 22; -fx-font-size:13px; -fx-cursor:hand;";
            btn.setStyle(normal + rest);
            btn.setOnMouseEntered(e -> btn.setStyle(hover + rest));
            btn.setOnMouseExited(e -> btn.setStyle(normal + rest));
            btn.setOnAction(e -> {
                result = b.value();
                stage.close();
            });
            btnRow.getChildren().add(btn);
        }

        // 内容可能很长（例如一整屏 Mod 冲突清单）：包一层滚动区，并限制最大高度，
        // 保证标题与底部按钮永远在屏幕内、按钮点得到。
        javafx.scene.control.ScrollPane scroll = new javafx.scene.control.ScrollPane(body);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroll.setStyle("-fx-background-color:transparent; -fx-background:transparent; -fx-padding:0;");

        VBox box = new VBox(14, titleRow, scroll, btnRow);
        box.setPadding(new Insets(0, 20, 18, 20));
        box.setPrefWidth(520);
        box.setMinWidth(520);
        box.setStyle("-fx-background-color:" + bg + "; -fx-background-radius:16; -fx-border-radius:16;"
                + " -fx-border-color:" + border + ";"
                + " -fx-effect:dropshadow(gaussian, rgba(0,0,0,0.55), 30, 0.18, 0, 10);");

        Scene scene = new Scene(box);
        scene.setFill(Color.TRANSPARENT);
        Ui.applyStylesheet(scene);
        stage.setScene(scene);
        stage.setResizable(false);
        stage.initModality(Modality.WINDOW_MODAL);

        Window owner = Ui.dialogOwner;
        if (owner == null) {
            for (Window w : Window.getWindows()) {
                if (w instanceof Stage s && s.isShowing()) {
                    owner = w;
                    break;
                }
            }
        }
        if (owner != null && owner.isShowing()) {
            stage.initOwner(owner);
        }

        javafx.stage.Screen screen = null;
        if (owner != null && owner.isShowing()) {
            var screens = javafx.stage.Screen.getScreensForRectangle(
                    owner.getX() + 1, owner.getY() + 1, 1, 1);
            if (!screens.isEmpty()) screen = screens.get(0);
        }
        if (screen == null) screen = javafx.stage.Screen.getPrimary();
        double maxBody = Math.max(180, screen.getVisualBounds().getHeight() * 0.62);
        scroll.setMaxHeight(maxBody);

        stage.setOnShown(ev -> {
            // ScrollPane 的 viewport 默认带底色，深色弹窗里会很突兀
            Node viewport = scroll.lookup(".viewport");
            if (viewport instanceof javafx.scene.layout.Region r) {
                r.setStyle("-fx-background-color: transparent;");
            }
            // 输入类弹窗（重命名 / 新建房间等）：打开后光标直接落在输入框里
            for (Node n : box.lookupAll(".text-field")) {
                if (n instanceof javafx.scene.control.TextField tf) {
                    tf.requestFocus();
                    tf.selectAll();
                    break;
                }
            }
            Window o = stage.getOwner();
            if (o != null) {
                stage.setX(o.getX() + (o.getWidth() - stage.getWidth()) / 2);
                stage.setY(o.getY() + (o.getHeight() - stage.getHeight()) / 2);
            }
        });
    }

    /** 阻塞显示，返回被点击按钮对应的返回值。 */
    public R showAndWait() {
        stage.showAndWait();
        return result;
    }
}
