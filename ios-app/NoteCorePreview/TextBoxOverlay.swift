import NoteCanvasPrototype
import UIKit

/// Parallel iOS textbox editor overlay (OBJ-01/02 MVP).
/// NOTE: Authored on Windows; requires macOS / Xcode compilation & `project.pbxproj` registration
/// alongside `D03-IOS-STORE-WIRE` / `F03-TEXTBOX-MVP` Apple verification.
final class TextBoxOverlayView: UIView {
    struct Style {
        var sizePoints: Double = 18
        var argb: UInt32 = 0xff253247
        var bold: Bool = false
        var fontRequest: String?
    }

    struct ResolvedFont {
        let font: UIFont
        let substituted: Bool
        let notice: String?
    }

    static func resolveFont(requested: String?, size: CGFloat, bold: Bool) -> ResolvedFont {
        let fallback = bold ? UIFont.boldSystemFont(ofSize: size) : UIFont.systemFont(ofSize: size)
        guard let requested, !requested.isEmpty else {
            return ResolvedFont(font: fallback, substituted: false, notice: nil)
        }
        if let custom = UIFont(name: requested, size: size) {
            return ResolvedFont(font: custom, substituted: false, notice: nil)
        }
        return ResolvedFont(
            font: fallback,
            substituted: true,
            notice: "字体「\(requested)」缺失，已临时替代为系统字体（原字体名已保留）"
        )
    }

    var onCommit: ((_ id: String, _ text: String, _ style: Style, _ compositionConfirmed: Bool) -> Bool)?
    var onDelete: ((_ id: String) -> Void)?
    var onClosed: (() -> Void)?

    private(set) var currentBoxId: String?
    private var activeStyle = Style()
    private let noticeLabel = UILabel()
    let textView = UITextView()

    var isOpen: Bool { currentBoxId != nil && !isHidden }
    var isCompositionConfirmed: Bool { textView.markedTextRange == nil }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isHidden = true
        backgroundColor = .systemBackground
        layer.cornerRadius = 12
        layer.borderWidth = 1
        layer.borderColor = UIColor.systemGray4.cgColor

        noticeLabel.font = .systemFont(ofSize: 12)
        noticeLabel.textColor = .systemOrange
        noticeLabel.isHidden = true
        noticeLabel.numberOfLines = 0

        textView.font = .systemFont(ofSize: 18)
        textView.layer.cornerRadius = 8
        textView.layer.borderWidth = 1
        textView.layer.borderColor = UIColor.systemGray5.cgColor

        let sizeButton = makeButton("18pt") { [weak self] in
            guard let self else { return }
            let next: Double = self.activeStyle.sizePoints == 14 ? 18 : (self.activeStyle.sizePoints == 18 ? 26 : 14)
            self.activeStyle.sizePoints = next
            self.applyStyle()
        }
        let boldButton = makeButton("B") { [weak self] in
            guard let self else { return }
            self.activeStyle.bold.toggle()
            self.applyStyle()
        }
        let deleteButton = makeButton("删除") { [weak self] in
            guard let self, let id = self.currentBoxId else { return }
            self.onDelete?(id)
            self.closeInternal()
        }
        let doneButton = makeButton("完成") { [weak self] in
            guard let self else { return }
            if self.commitCurrent(forceFinish: true) {
                self.closeInternal()
            }
        }

        let bar = UIStackView(arrangedSubviews: [sizeButton, boldButton, deleteButton, doneButton])
        bar.axis = .horizontal
        bar.spacing = 8
        bar.distribution = .fillEqually

        let stack = UIStackView(arrangedSubviews: [noticeLabel, textView, bar])
        stack.axis = .vertical
        stack.spacing = 6
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)
        NSLayoutConstraint.activate([
            stack.topAnchor.constraint(equalTo: topAnchor, constant: 8),
            stack.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 12),
            stack.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -12),
            stack.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -8),
            textView.heightAnchor.constraint(greaterThanOrEqualToConstant: 72)
        ])
    }

    required init?(coder: NSCoder) { fatalError("Programmatic only") }

    private func makeButton(_ title: String, action: @escaping () -> Void) -> UIButton {
        let button = UIButton(type: .system)
        button.setTitle(title, for: .normal)
        button.backgroundColor = .secondarySystemBackground
        button.layer.cornerRadius = 8
        button.addAction(UIAction { _ in action() }, for: .touchUpInside)
        return button
    }

    func openFor(id: String, text: String, style: Style) {
        currentBoxId = id
        activeStyle = style
        textView.text = text
        applyStyle()
        isHidden = false
        textView.becomeFirstResponder()
    }

    func commitCurrent(forceFinish: Bool = false) -> Bool {
        guard let id = currentBoxId else { return true }
        if forceFinish {
            textView.unmarkText()
        }
        let confirmed = isCompositionConfirmed
        return onCommit?(id, textView.text ?? "", activeStyle, confirmed) ?? false
    }

    private func applyStyle() {
        let resolved = Self.resolveFont(
            requested: activeStyle.fontRequest,
            size: CGFloat(activeStyle.sizePoints),
            bold: activeStyle.bold
        )
        textView.font = resolved.font
        let r = CGFloat((activeStyle.argb >> 16) & 0xff) / 255.0
        let g = CGFloat((activeStyle.argb >> 8) & 0xff) / 255.0
        let b = CGFloat(activeStyle.argb & 0xff) / 255.0
        let a = CGFloat((activeStyle.argb >> 24) & 0xff) / 255.0
        textView.textColor = UIColor(red: r, green: g, blue: b, alpha: a)
        noticeLabel.text = resolved.notice
        noticeLabel.isHidden = resolved.notice == nil
    }

    private func closeInternal() {
        currentBoxId = nil
        isHidden = true
        textView.resignFirstResponder()
        onClosed?()
    }
}
