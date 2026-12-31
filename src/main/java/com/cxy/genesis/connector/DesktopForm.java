package com.cxy.genesis.connector;

import javax.swing.*;
import java.awt.*;
import java.util.List;

/** 首次配置和暂停后的修改共用此表单。所有控件只从 Swing 事件线程访问。 */
final class DesktopForm extends JPanel {
    private final JTextField api = new JTextField();
    private final JTextField connector = new JTextField(), site = new JTextField();
    private final JTextField station = new JTextField(), library = new JTextField();
    private final JTextField gateway = new JTextField(), work = new JTextField();
    private final JComboBox<String> session = new JComboBox<>();
    private final JCheckBox demo = new JCheckBox("隔离局域网演示（HTTP 明文，无设备认证）");
    private final JCheckBox write = new JCheckBox("允许回写到新 Job");
    private final JTextField database = new JTextField(12);
    private final JPasswordField code = new JPasswordField();
    private final JButton browseExe = new JButton("选择程序"), browseWork = new JButton("选择目录");

    DesktopForm() {
        super(new GridBagLayout());
        session.setEditable(true);
        database.setEditable(false);
        code.setToolTipText("仅首次激活时填写，已激活请留空。");
        api.setToolTipText("填写完整 API 根地址，包含 /api/ai/genesis-demo/v1 或现场分配的路径。");
        work.setToolTipText("请选择当前用户独占的本地英文路径，不含空格。升级沿用原工作目录。");
        browseExe.addActionListener(e -> choose(gateway, false));
        browseWork.addActionListener(e -> choose(work, true));
        demo.addActionListener(e -> {
            code.setText("");
            code.setEnabled(!demo.isSelected());
        });

        section("01    Genesis 工作站", 0);
        field("Gateway", gateway, browseExe, 1);
        field("工作目录", work, browseWork, 2);
        field("登录会话", session, null, 3);
        JPanel permissions = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
        permissions.add(database);
        permissions.add(Box.createHorizontalStrut(12));
        permissions.add(write);
        field("物理库", permissions, null, 4);
        section("02    拼板助手连接", 5);
        field("接口地址", api, null, 6);
        var ids = new JPanel(new GridLayout(1, 4, 12, 0));
        for (var entry : List.of(pair("连接器 ID", connector), pair("现场 ID", site),
                pair("工作站 ID", station), pair("逻辑库 ID", library))) ids.add(entry);
        field("平台标识", ids, null, 7);
        field("接入模式", demo, null, 8);
        field("首次激活码", code, null, 9);
    }

    private static JPanel pair(String name, JTextField input) {
        var p = new JPanel(new BorderLayout(0, 4));
        p.add(new JLabel(name), BorderLayout.NORTH);
        p.add(input, BorderLayout.CENTER);
        return p;
    }

    private void section(String title, int y) {
        var label = new JLabel(title);
        label.setFont(label.getFont().deriveFont(Font.BOLD, 15f));
        label.setForeground(new Color(0x006B61));
        place(label, 0, y, 3, 1, 12);
    }

    private void field(String name, JComponent value, JButton browse, int y) {
        var label = new JLabel(name);
        label.setLabelFor(value);
        place(label, 0, y, 1, 0, 4);
        place(value, 1, y, browse == null ? 2 : 1, 1, 4);
        if (browse != null) place(browse, 2, y, 1, 0, 4);
    }

    private void place(Component c, int x, int y, int span, double weight, int top) {
        add(c, new GridBagConstraints(x, y, span, 1, weight, 0, GridBagConstraints.WEST,
                GridBagConstraints.HORIZONTAL, new Insets(top, 6, 4, 6), 0, 4));
    }

    private void choose(JTextField field, boolean folder) {
        var chooser = new JFileChooser();
        chooser.setFileSelectionMode(folder ? JFileChooser.DIRECTORIES_ONLY : JFileChooser.FILES_ONLY);
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        field.setText(chooser.getSelectedFile().getAbsolutePath());
        if (!folder) {
            session.removeAllItems();
            session.setSelectedItem("");
            database.setText("");
            write.setSelected(false);
            write.setEnabled(false);
        }
    }

    void edit(boolean enabled) {
        for (var c : List.of(api, connector, site, station, library, gateway, work, session, browseExe, browseWork, demo))
            c.setEnabled(enabled);
        code.setEnabled(enabled && !demo.isSelected());
        write.setEnabled(enabled && !database.getText().isBlank());
    }

    void fill(DesktopSettings s) {
        api.setText(s.api());
        connector.setText(s.connector());
        site.setText(s.site());
        station.setText(s.stationId());
        library.setText(s.library());
        gateway.setText(s.gateway());
        session.setSelectedItem(s.session());
        work.setText(s.work());
        demo.setSelected(s.demo());
        database.setText(s.panelDatabase());
        write.setSelected(!s.panelDatabase().isEmpty());
        edit(true);
    }

    void suggestGateway(String file) {
        if (gateway.getText().isBlank()) gateway.setText(file);
    }

    void detected(DesktopSettings.Detection found) {
        String selected = sessionName();
        session.removeAllItems();
        for (String option : found.sessions()) session.addItem(option);
        // 单一会话可填入空字段，不能把已有绑定偷偷切给另一个人。
        if (selected.isEmpty() && found.sessions().size() == 1) selected = found.sessions().getFirst();
        session.setSelectedItem(selected);
        if (!database.getText().equals(found.database())) write.setSelected(false);
        database.setText(found.database());
        write.setEnabled(!found.database().isEmpty());
    }

    private String sessionName() {
        return java.util.Objects.toString(session.getEditor().getItem(), "").strip();
    }

    DesktopSettings settings() {
        return new DesktopSettings(api.getText().strip(),connector.getText().strip(),site.getText().strip(),
                station.getText().strip(),library.getText().strip(),gateway.getText().strip(),sessionName(),
                work.getText().strip(),demo.isSelected(),write.isSelected() ? database.getText() : "");
    }

    char[] takeCode() {
        char[] result = code.getPassword();
        code.setText("");
        return result;
    }
}
