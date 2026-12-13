package logbook.messageflow.plugin.gui;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Alert.AlertType;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.Slider;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import logbook.messageflow.config.MessageFlowConfig;
import logbook.messageflow.web.PairedWebSocketHandler;

/**
 * messageflowの設定 (ポート番号・ペアリングキー・受け渡し方式・切断の通知・デバッグログ有無) をGUIから変更するためのダイアログ。
 * ペアリングキーは表示とコピー・作り直しだけ (作り直しは、保存を待たずにすぐ反映する)。
 *
 * ポート番号の変更はサーバーの動的再起動を行わない (安全性・実装コストの都合上)ため、
 * ポート番号を変更した場合のみ「航海日誌改の再起動が必要」であることを案内する。
 * 受け渡し方式とデバッグログの有無は、保存と同時にその場で反映される。
 */
public final class MessageFlowSettingsDialog {

    private MessageFlowSettingsDialog() {
    }

    public static void show(Window owner) {
        MessageFlowConfig config = MessageFlowConfig.getInstance();
        int currentPort = config.getKoukainissikaiMessageFlowPort();
        int currentKaiPort = config.getKoukainissikaiPort();

        Label portLabel = new Label("messageflowポート番号:");
        TextField portField = new TextField(String.valueOf(currentPort));

        Label kaiPortLabel = new Label("航海日誌改ポート番号:");
        TextField kaiPortField = new TextField(String.valueOf(currentKaiPort));

        Label errorLabel = new Label();
        errorLabel.setStyle("-fx-text-fill: crimson;");

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        ColumnConstraints labelColumn = new ColumnConstraints();
        ColumnConstraints fieldColumn = new ColumnConstraints();
        fieldColumn.setHgrow(Priority.ALWAYS);
        grid.getColumnConstraints().addAll(labelColumn, fieldColumn);

        grid.addRow(0, portLabel, portField);
        grid.addRow(1, kaiPortLabel, kaiPortField);

        // ペアリングキー: 送り手 (拡張機能・七四式フック) に同じキーを入力すると、つながる
        TextField keyField = new TextField(config.getPairingKey());
        keyField.setEditable(false);
        keyField.setStyle("-fx-font-family: monospace;");
        HBox.setHgrow(keyField, Priority.ALWAYS);
        Button copyKeyButton = new Button("コピー");
        Button regenerateKeyButton = new Button("作り直す");
        HBox keyBox = new HBox(5, keyField, copyKeyButton, regenerateKeyButton);
        keyBox.setAlignment(Pos.CENTER_LEFT);
        grid.addRow(2, new Label("ペアリングキー:"), keyBox);
        Label keyNote = new Label(
                "送り手 (Chrome 拡張・Firefox 拡張の設定画面、七四式フックの set-key.bat) に、このキーを入力します。");
        keyNote.setWrapText(true);
        keyNote.setStyle("-fx-font-size: 11px;");

        copyKeyButton.setOnAction(e -> {
            ClipboardContent content = new ClipboardContent();
            content.putString(config.getPairingKey());
            Clipboard.getSystemClipboard().setContent(content);
            keyNote.setText("キーをコピーしました。送り手の設定に貼り付けてください。");
        });

        // ペアリングに対応していない送り手 (元の DevTools 拡張など) からも受け付けるか。既定は ON
        CheckBox acceptUnpairedCheck = new CheckBox("ペアリングキーを使わない送り手からも受け取る");
        acceptUnpairedCheck.setSelected(config.isAcceptUnpairedSenders());
        Label acceptUnpairedNote = new Label(
                "元の DevTools 拡張などのための設定です。すべての送り手にペアリングキーを入力したら、OFF にしてください (OFF にすると、キーを使わない送り手は切断されます)。");
        acceptUnpairedNote.setWrapText(true);
        acceptUnpairedNote.setStyle("-fx-font-size: 11px;");

        CheckBox directDispatchCheck = new CheckBox("通信内容を航海日誌改へ直接渡す (推奨)");
        directDispatchCheck.setSelected(config.isDirectDispatch());
        Label directDispatchNote = new Label(
                "OFFにすると、従来と同じく航海日誌改のプロキシ(航海日誌改ポート番号)を経由して渡します。");
        directDispatchNote.setWrapText(true);
        directDispatchNote.setStyle("-fx-font-size: 11px;");

        CheckBox disconnectNotifyCheck = new CheckBox("接続が切れたときに通知する (音とポップアップ)");
        disconnectNotifyCheck.setSelected(config.isDisconnectNotify());
        Label disconnectNotifyNote = new Label(
                "Chromeの DevTools (logbook-kai パネル) を閉じたときなどに知らせます。");
        disconnectNotifyNote.setWrapText(true);
        disconnectNotifyNote.setStyle("-fx-font-size: 11px;");

        Slider graceSlider = new Slider(MessageFlowConfig.GRACE_MIN_SECONDS, MessageFlowConfig.GRACE_MAX_SECONDS,
                config.getDisconnectGraceSeconds());
        graceSlider.setMajorTickUnit(1);
        graceSlider.setMinorTickCount(0);
        graceSlider.setSnapToTicks(true);
        HBox.setHgrow(graceSlider, Priority.ALWAYS);
        Label graceValueLabel = new Label();
        graceValueLabel.setMinWidth(40);
        graceSlider.valueProperty().addListener((obs, oldValue, newValue) ->
                graceValueLabel.setText(newValue.intValue() + " 秒"));
        graceValueLabel.setText((int) graceSlider.getValue() + " 秒");
        HBox graceBox = new HBox(10, new Label("通知までの猶予:"), graceSlider, graceValueLabel);
        graceBox.setAlignment(Pos.CENTER_LEFT);
        Label graceNote = new Label(
                "全ての接続が切れてから、この秒数が経っても戻らないときに通知します。"
                        + "短くしすぎると、一瞬の切断でも通知されます (拡張の再接続は切断の約3秒後)。");
        graceNote.setWrapText(true);
        graceNote.setStyle("-fx-font-size: 11px;");
        graceBox.disableProperty().bind(disconnectNotifyCheck.selectedProperty().not());
        graceNote.disableProperty().bind(disconnectNotifyCheck.selectedProperty().not());

        CheckBox debugLogCheck = new CheckBox("デバッグログを出力する (通信内容の詳細をログに記録)");
        debugLogCheck.setSelected(config.isDebugLogEnabled());

        Label noteLabel = new Label(
                "※ ポート番号の変更を反映するには航海日誌改の再起動が必要です。\n"
                        + "航海日誌改ポート番号を本体の設定と同じ値にすると、以後は本体の設定に自動で追従します。\n"
                        + "受け渡し方式・切断の通知・デバッグログの設定はすぐに反映されます。");
        noteLabel.setWrapText(true);

        Button saveButton = new Button("保存");
        Button cancelButton = new Button("キャンセル");

        HBox buttonBox = new HBox(10);
        buttonBox.setAlignment(Pos.CENTER_RIGHT);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        buttonBox.getChildren().addAll(spacer, cancelButton, saveButton);

        VBox acceptUnpairedBox = new VBox(3, acceptUnpairedCheck, acceptUnpairedNote);
        VBox dispatchBox = new VBox(3, directDispatchCheck, directDispatchNote);
        VBox notifyBox = new VBox(5, disconnectNotifyCheck, disconnectNotifyNote, graceBox, graceNote);
        VBox root = new VBox(12, grid, keyNote, acceptUnpairedBox, dispatchBox, notifyBox, debugLogCheck, noteLabel, errorLabel,
                buttonBox);
        root.setPadding(new Insets(15));

        Stage stage = new Stage();
        stage.setTitle("MessageFlow 設定");
        stage.initOwner(owner);
        stage.initModality(Modality.WINDOW_MODAL);
        stage.setScene(new Scene(root, 600, 640));

        cancelButton.setOnAction(e -> stage.close());

        // キーの作り直しは、保存を待たずにすぐ反映する (今つながっている送り手は切れる)
        regenerateKeyButton.setOnAction(e -> {
            Alert confirm = new Alert(AlertType.CONFIRMATION);
            confirm.initOwner(stage);
            confirm.setTitle("MessageFlow 設定");
            confirm.setHeaderText(null);
            confirm.setContentText("ペアリングキーを作り直します。接続中の送り手は切断され、"
                    + "すべての送り手に新しいキーを入力し直すまで接続できません。よろしいですか？");
            if (confirm.showAndWait().filter(ButtonType.OK::equals).isEmpty()) {
                return;
            }
            String newKey = config.regeneratePairingKey();
            if (newKey == null) {
                errorLabel.setText("設定ファイルに保存できなかったため、キーは作り直していません (現在のキーのままです)。");
                return;
            }
            keyField.setText(newKey);
            PairedWebSocketHandler.closeAll();
            keyNote.setText("キーを作り直しました。すべての送り手に、新しいキーを入力してください。");
        });

        saveButton.setOnAction(e -> {
            Integer port = parsePort(portField.getText());
            Integer kaiPort = parsePort(kaiPortField.getText());
            if (port == null || kaiPort == null) {
                errorLabel.setText("ポート番号は1〜65535の数値で入力してください。");
                return;
            }
            boolean portChanged = port != currentPort || kaiPort != currentKaiPort;

            config.setKoukainissikaiMessageFlowPort(port);
            config.setKoukainissikaiPort(kaiPort);
            config.setDirectDispatch(directDispatchCheck.isSelected());
            config.setDisconnectNotify(disconnectNotifyCheck.isSelected());
            config.setDisconnectGraceSeconds((int) graceSlider.getValue());
            config.setDebugLogEnabled(debugLogCheck.isSelected());
            boolean closeUnpaired = config.isAcceptUnpairedSenders() && !acceptUnpairedCheck.isSelected();
            config.setAcceptUnpairedSenders(acceptUnpairedCheck.isSelected());
            config.save();
            if (closeUnpaired) {
                // OFF にしたら、キーで確認していない接続 (従来の送り手) を閉じる
                PairedWebSocketHandler.closeUnpaired();
            }

            stage.close();

            Alert alert = new Alert(AlertType.INFORMATION);
            alert.initOwner(owner);
            alert.setTitle("MessageFlow 設定");
            alert.setHeaderText(null);
            alert.setContentText(portChanged
                    ? "設定を保存しました。ポート番号の変更を反映するには航海日誌改を再起動してください。"
                    : "設定を保存しました。");
            alert.showAndWait();
        });

        stage.showAndWait();
    }

    private static Integer parsePort(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (!trimmed.matches("\\d+")) {
            return null;
        }
        try {
            int value = Integer.parseInt(trimmed);
            if (value < 1 || value > 65535) {
                return null;
            }
            return value;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
