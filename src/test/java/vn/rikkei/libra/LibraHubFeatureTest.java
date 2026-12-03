package vn.rikkei.libra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.libra.book.Book;
import vn.rikkei.libra.book.BookRepository;
import vn.rikkei.libra.loan.Loan;
import vn.rikkei.libra.loan.LoanRepository;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class LibraHubFeatureTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private BookRepository bookRepository;

    @Autowired
    private LoanRepository loanRepository;

    // ---- Mục 4.1: Kiểm chứng sửa lỗi B1, B2, B3 ----

    @Test
    void b1_timKiemKhongPhanBietHoaThuongTheoTenSachVaTacGia() throws Exception {
        mvc.perform(get("/api/books").param("keyword", "holmes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].title").value("Sherlock Holmes Toàn Tập"));

        mvc.perform(get("/api/books").param("keyword", "hawking"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(2)))
                .andExpect(jsonPath("$.content[0].author").value("Stephen Hawking"))
                .andExpect(jsonPath("$.content[1].author").value("Stephen Hawking"));

        mvc.perform(get("/api/books").param("genre", "SCIENCE").param("keyword", "vũ trụ"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].title").value("Vũ Trụ Trong Vỏ Hạt Dẻ"));
    }

    @Test
    void b2VaB3_muonSachHan14NgayVaTraSachTangAvailableCopies() throws Exception {
        int copiesBefore = bookRepository.findById(3L).orElseThrow().getAvailableCopies();
        LocalDate today = LocalDate.now();

        MvcResult borrowResult = mvc.perform(post("/api/loans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bookId": 3, "readerEmail": "test.reader@example.com"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.borrowedAt").value(today.toString()))
                .andExpect(jsonPath("$.dueDate").value(today.plusDays(14).toString()))
                .andReturn();

        JsonNode created = objectMapper.readTree(borrowResult.getResponse().getContentAsString());
        long loanId = created.get("id").asLong();

        mvc.perform(get("/api/books/3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCopies").value(copiesBefore - 1));

        mvc.perform(post("/api/loans/{id}/return", loanId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returnedAt").value(today.toString()));

        mvc.perform(get("/api/books/3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCopies").value(copiesBefore));
    }

    // ---- Mục 4.2.1: Gia hạn POST /api/loans/{id}/renew ----

    @Test
    void renew_thanhCongVaChanLanThu3() throws Exception {
        LocalDate today = LocalDate.now();
        Book book = bookRepository.findById(1L).orElseThrow();

        // Tạo lượt mượn có hạn trả đúng hôm nay (vẫn phải gia hạn được)
        Loan dueTodayLoan = new Loan();
        dueTodayLoan.setBook(book);
        dueTodayLoan.setReaderEmail("due.today@example.com");
        dueTodayLoan.setBorrowedAt(today.minusDays(14));
        dueTodayLoan.setDueDate(today);
        dueTodayLoan.setRenewCount(0);
        dueTodayLoan = loanRepository.saveAndFlush(dueTodayLoan);

        // Gia hạn lần 1: dueDate = today + 7, renewCount = 1
        mvc.perform(post("/api/loans/{id}/renew", dueTodayLoan.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(dueTodayLoan.getId()))
                .andExpect(jsonPath("$.dueDate").value(today.plusDays(7).toString()))
                .andExpect(jsonPath("$.renewCount").value(1));

        // Gia hạn lần 2: dueDate = today + 14, renewCount = 2
        mvc.perform(post("/api/loans/{id}/renew", dueTodayLoan.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dueDate").value(today.plusDays(14).toString()))
                .andExpect(jsonPath("$.renewCount").value(2));

        // Gia hạn lần 3: bị chặn 409 RENEW_LIMIT
        mvc.perform(post("/api/loans/{id}/renew", dueTodayLoan.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("RENEW_LIMIT"));
    }

    @Test
    void renew_kiemTraCacMaLoiTheoDungThuTu() throws Exception {
        // 404 NOT_FOUND
        mvc.perform(post("/api/loans/99999/renew"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        // Loan 3 trong data.sql đã trả (và due_date cũng quá hạn) -> ưu tiên 409 ALREADY_RETURNED
        mvc.perform(post("/api/loans/3/renew"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("ALREADY_RETURNED"));

        // Loan 2 trong data.sql chưa trả nhưng quá hạn 6 ngày -> 409 OVERDUE
        mvc.perform(post("/api/loans/2/renew"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("OVERDUE"));

        // Tạo lượt mượn vừa quá hạn vừa renewCount=2 -> ưu tiên 409 OVERDUE trước RENEW_LIMIT
        Book book = bookRepository.findById(2L).orElseThrow();
        Loan overdueAndMaxRenew = new Loan();
        overdueAndMaxRenew.setBook(book);
        overdueAndMaxRenew.setReaderEmail("order.check@example.com");
        overdueAndMaxRenew.setBorrowedAt(LocalDate.now().minusDays(30));
        overdueAndMaxRenew.setDueDate(LocalDate.now().minusDays(1));
        overdueAndMaxRenew.setRenewCount(2);
        overdueAndMaxRenew = loanRepository.saveAndFlush(overdueAndMaxRenew);

        mvc.perform(post("/api/loans/{id}/renew", overdueAndMaxRenew.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("OVERDUE"));
    }

    // ---- Mục 4.2.2: Lượt mượn của bạn đọc GET /api/readers/{email}/loans ----

    @Test
    void readerLoans_dungThuTuTrangThaiLocVaPhiTreHan() throws Exception {
        // an.nguyen@example.com có 2 lượt: id=2 (dueDate -6, OVERDUE, 6 ngày -> 30000), id=1 (dueDate +9, ACTIVE, 0)
        mvc.perform(get("/api/readers/an.nguyen@example.com/loans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].id").value(2))
                .andExpect(jsonPath("$[0].bookTitle").value("Sherlock Holmes Toàn Tập"))
                .andExpect(jsonPath("$[0].status").value("OVERDUE"))
                .andExpect(jsonPath("$[0].overdueDays").value(6))
                .andExpect(jsonPath("$[0].lateFee").value(30000))
                .andExpect(jsonPath("$[1].id").value(1))
                .andExpect(jsonPath("$[1].status").value("ACTIVE"))
                .andExpect(jsonPath("$[1].overdueDays").value(0))
                .andExpect(jsonPath("$[1].lateFee").value(0));

        // Lọc theo status=OVERDUE
        mvc.perform(get("/api/readers/an.nguyen@example.com/loans").param("status", "OVERDUE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(2));

        // binh.tran@example.com: id=3 trả muộn 4 ngày (due -16, returned -12 -> 20000)
        mvc.perform(get("/api/readers/binh.tran@example.com/loans").param("status", "RETURNED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(3))
                .andExpect(jsonPath("$[0].status").value("RETURNED"))
                .andExpect(jsonPath("$[0].overdueDays").value(4))
                .andExpect(jsonPath("$[0].lateFee").value(20000));

        // status lạ -> 400 BAD_REQUEST
        mvc.perform(get("/api/readers/an.nguyen@example.com/loans").param("status", "INVALID"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        // Bạn đọc chưa mượn lần nào -> 200 với mảng rỗng
        mvc.perform(get("/api/readers/chua.muon@example.com/loans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void readerLoans_traSomHanHomNayVaSapXepCungDueDateTheoId() throws Exception {
        LocalDate today = LocalDate.now();
        Book book1 = bookRepository.findById(1L).orElseThrow();
        Book book2 = bookRepository.findById(2L).orElseThrow();

        // Lượt 1: trả sớm 3 ngày -> RETURNED, overdueDays = 0, lateFee = 0
        Loan earlyReturn = new Loan();
        earlyReturn.setBook(book1);
        earlyReturn.setReaderEmail("edge.case@example.com");
        earlyReturn.setBorrowedAt(today.minusDays(14));
        earlyReturn.setDueDate(today);
        earlyReturn.setReturnedAt(today.minusDays(3));
        earlyReturn.setRenewCount(0);
        earlyReturn = loanRepository.saveAndFlush(earlyReturn);

        // Lượt 2: hạn đúng hôm nay, chưa trả -> ACTIVE, overdueDays = 0, lateFee = 0
        Loan dueTodayActive = new Loan();
        dueTodayActive.setBook(book2);
        dueTodayActive.setReaderEmail("edge.case@example.com");
        dueTodayActive.setBorrowedAt(today.minusDays(14));
        dueTodayActive.setDueDate(today);
        dueTodayActive.setRenewCount(0);
        dueTodayActive = loanRepository.saveAndFlush(dueTodayActive);

        assertThat(earlyReturn.getId()).isLessThan(dueTodayActive.getId());

        mvc.perform(get("/api/readers/edge.case@example.com/loans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].id").value(earlyReturn.getId()))
                .andExpect(jsonPath("$[0].status").value("RETURNED"))
                .andExpect(jsonPath("$[0].overdueDays").value(0))
                .andExpect(jsonPath("$[0].lateFee").value(0))
                .andExpect(jsonPath("$[1].id").value(dueTodayActive.getId()))
                .andExpect(jsonPath("$[1].status").value("ACTIVE"))
                .andExpect(jsonPath("$[1].overdueDays").value(0))
                .andExpect(jsonPath("$[1].lateFee").value(0));
    }
}
