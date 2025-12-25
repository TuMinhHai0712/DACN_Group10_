package com.vuhien.application.service.impl;

import com.vuhien.application.entity.*;
import com.vuhien.application.exception.BadRequestException;
import com.vuhien.application.exception.InternalServerException;
import com.vuhien.application.exception.NotFoundException;
import com.vuhien.application.model.dto.OrderDetailDTO;
import com.vuhien.application.model.dto.OrderInfoDTO;
import com.vuhien.application.model.request.CreateOrderRequest;
import com.vuhien.application.model.request.UpdateDetailOrder;
import com.vuhien.application.model.request.UpdateStatusOrderRequest;
import com.vuhien.application.repository.OrderRepository;
import com.vuhien.application.repository.ProductRepository;
import com.vuhien.application.repository.ProductSizeRepository;
import com.vuhien.application.repository.StatisticRepository;
import com.vuhien.application.service.OrderService;
import com.vuhien.application.service.PromotionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Controller;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

import static com.vuhien.application.config.Contant.*;

@Controller
public class OrderServiceImpl implements OrderService {

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private ProductSizeRepository productSizeRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PromotionService promotionService;

    @Autowired
    private StatisticRepository statisticRepository;

    @Override
    public Page<Order> adminGetListOrders(String id, String name, String phone, String status, String product, int page) {
        page--;
        if (page < 0) {
            page = 0;
        }
        int limit = 10;
        Pageable pageable = PageRequest.of(page, limit, Sort.by("created_at").descending());
        return orderRepository.adminGetListOrder(id, name, phone, status, product, pageable);
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public Order createOrder(CreateOrderRequest createOrderRequest, long userId) {

        // 1. Kiểm tra sản phẩm
        Optional<Product> productOpt = productRepository.findById(createOrderRequest.getProductId());
        if (productOpt.isEmpty()) {
            throw new NotFoundException("Sản phẩm không tồn tại!");
        }
        Product product = productOpt.get();

        // 2. Kiểm tra size và số lượng tồn kho
        ProductSize productSize = productSizeRepository.checkProductAndSizeAvailable(createOrderRequest.getProductId(), createOrderRequest.getSize());
        if (productSize == null) {
            throw new BadRequestException("Size giày này tạm hết hàng!");
        }
        // Kiểm tra đủ số lượng không
        int quantityBuy = createOrderRequest.getQuantity() > 0 ? createOrderRequest.getQuantity() : 1;
        if (productSize.getQuantity() < quantityBuy) {
            throw new BadRequestException("Kho chỉ còn " + productSize.getQuantity() + " đôi, không đủ số lượng bạn đặt!");
        }

        // 3. Kiểm tra giá (Tránh hack giá)
        if (product.getSalePrice() != createOrderRequest.getProductPrice()) {
            throw new BadRequestException("Giá sản phẩm đã thay đổi, vui lòng tải lại trang!");
        }

        // 4. Tạo đơn hàng
        Order order = new Order();
        User user = new User();
        user.setId(userId);
        order.setCreatedBy(user);
        order.setBuyer(user);
        order.setCreatedAt(new Timestamp(System.currentTimeMillis()));
        order.setReceiverAddress(createOrderRequest.getReceiverAddress());
        order.setReceiverName(createOrderRequest.getReceiverName());
        order.setReceiverPhone(createOrderRequest.getReceiverPhone());
        order.setNote(createOrderRequest.getNote());
        order.setSize(createOrderRequest.getSize());
        order.setPrice(createOrderRequest.getProductPrice());

        // SỬA: Lưu số lượng khách mua
        order.setQuantity(quantityBuy);

        // SỬA: Tính lại tổng tiền (Giá x Số lượng)
        long totalPrice = createOrderRequest.getProductPrice() * quantityBuy;
        order.setTotalPrice(totalPrice);

        order.setStatus(ORDER_STATUS); // Chờ xác nhận
        order.setProduct(product);

        orderRepository.save(order);

        // 5. QUAN TRỌNG: Trừ kho ngay lập tức
        // (Khách đặt là trừ luôn để giữ hàng, nếu hủy đơn thì cộng lại sau)
        productSizeRepository.minusProductBySize(product.getId(), createOrderRequest.getSize(), quantityBuy);

        return order;
    }

    @Override
    public void updateDetailOrder(UpdateDetailOrder updateDetailOrder, long id, long userId) {
        //Kiểm trả có đơn hàng
        Optional<Order> rs = orderRepository.findById(id);
        if (rs.isEmpty()) {
            throw new NotFoundException("Đơn hàng không tồn tại");
        }

        Order order = rs.get();
        //Kiểm tra trạng thái đơn hàng
        if (order.getStatus() != ORDER_STATUS) {
            throw new BadRequestException("Chỉ cập nhật đơn hàng ở trạng thái chờ lấy hàng");
        }

        //Kiểm tra size sản phẩm
        Optional<Product> product = productRepository.findById(updateDetailOrder.getProductId());
        if (product.isEmpty()) {
            throw new BadRequestException("Sản phẩm không tồn tại");
        }
        //Kiểm tra giá
        if (product.get().getSalePrice() != updateDetailOrder.getProductPrice()) {
            throw new BadRequestException("Giá sản phẩm thay đổi vui lòng đặt hàng lại");
        }

        ProductSize productSize = productSizeRepository.checkProductAndSizeAvailable(updateDetailOrder.getProductId(), updateDetailOrder.getSize());
        if (productSize == null) {
            throw new BadRequestException("Size giày sản phẩm tạm hết, Vui lòng chọn sản phẩm khác");
        }

        //Kiểm tra khuyến mại
        if (updateDetailOrder.getCouponCode() != "") {
            Promotion promotion = promotionService.checkPromotion(updateDetailOrder.getCouponCode());
            if (promotion == null) {
                throw new NotFoundException("Mã khuyến mãi không tồn tại hoặc chưa được kích hoạt");
            }
            long promotionPrice = promotionService.calculatePromotionPrice(updateDetailOrder.getProductPrice(), promotion);
            if (promotionPrice != updateDetailOrder.getTotalPrice()) {
                throw new BadRequestException("Tổng giá trị đơn hàng thay đổi. Vui lòng kiểm tra và đặt lại đơn hàng");
            }
            Order.UsedPromotion usedPromotion = new Order.UsedPromotion(updateDetailOrder.getCouponCode(), promotion.getDiscountType(), promotion.getDiscountValue(), promotion.getMaximumDiscountValue());
            order.setPromotion(usedPromotion);
        }

        order.setModifiedAt(new Timestamp(System.currentTimeMillis()));
        order.setProduct(product.get());
        order.setSize(updateDetailOrder.getSize());
        order.setPrice(updateDetailOrder.getProductPrice());
        order.setTotalPrice(updateDetailOrder.getTotalPrice());


        order.setStatus(ORDER_STATUS);
        User user = new User();
        user.setId(userId);
        order.setModifiedBy(user);
        try {
            orderRepository.save(order);
        } catch (Exception e) {
            throw new InternalServerException("Lỗi khi cập nhật");
        }
    }


    @Override
    public Order findOrderById(long id) {
        Optional<Order> order = orderRepository.findById(id);
        if (order.isEmpty()) {
            throw new NotFoundException("Đơn hàng không tồn tại");
        }
        return order.get();
    }

    @Override
    public void updateStatusOrder(UpdateStatusOrderRequest updateStatusOrderRequest, long orderId, long userId) {
        Optional<Order> rs = orderRepository.findById(orderId);
        if (rs.isEmpty()) {
            throw new NotFoundException("Đơn hàng không tồn tại");
        }
        Order order = rs.get();

        // Validate trạng thái mới
        boolean check = false;
        for (Integer status : LIST_ORDER_STATUS) {
            if (status == updateStatusOrderRequest.getStatus()) {
                check = true;
                break;
            }
        }
        if (!check) {
            throw new BadRequestException("Trạng thái đơn hàng không hợp lệ");
        }

        int oldStatus = order.getStatus();
        int newStatus = updateStatusOrderRequest.getStatus();

        // LOGIC XỬ LÝ KHO VÀ DOANH THU
        // 1. Nếu đơn đang Chờ/Giao mà bị HỦY hoặc TRẢ HÀNG => Phải HOÀN LẠI KHO
        if ((oldStatus == ORDER_STATUS || oldStatus == DELIVERY_STATUS) &&
                (newStatus == CANCELED_STATUS || newStatus == RETURNED_STATUS)) {

            productSizeRepository.plusProductBySize(order.getProduct().getId(), order.getSize(), order.getQuantity());

            // 2. Nếu đơn đang Hoàn thành mà bị TRẢ HÀNG => Hoàn kho + Trừ 'Đã bán' + Trừ doanh thu
        } else if (oldStatus == COMPLETED_STATUS && newStatus == RETURNED_STATUS) {

            productSizeRepository.plusProductBySize(order.getProduct().getId(), order.getSize(), order.getQuantity());
            productRepository.minusProductTotalSold(order.getProduct().getId(), order.getQuantity());
            updateStatistic(order.getTotalPrice(), order.getQuantity(), order);

            // 3. Nếu đơn chuyển sang HOÀN THÀNH => Cộng 'Đã bán' + Cộng doanh thu
            // (Lưu ý: Kho đã trừ lúc tạo đơn rồi nên không trừ nữa)
        } else if (newStatus == COMPLETED_STATUS) {

            // Chỉ cộng nếu trạng thái cũ chưa phải là hoàn thành
            if (oldStatus != COMPLETED_STATUS) {
                productRepository.plusProductTotalSold(order.getProduct().getId(), order.getQuantity());
                statistic(order.getTotalPrice(), order.getQuantity(), order);
            }
        }

        // Cập nhật thông tin đơn hàng
        User user = new User();
        user.setId(userId);
        order.setModifiedBy(user);
        order.setModifiedAt(new Timestamp(System.currentTimeMillis()));
        order.setNote(updateStatusOrderRequest.getNote());
        order.setStatus(newStatus);

        try {
            orderRepository.save(order);
        } catch (Exception e) {
            throw new InternalServerException("Lỗi khi cập nhật trạng thái");
        }
    }

    @Override
    public List<OrderInfoDTO> getListOrderOfPersonByStatus(int status, long userId) {
        List<OrderInfoDTO> list = orderRepository.getListOrderOfPersonByStatus(status, userId);

        for (OrderInfoDTO dto : list) {
            for (int i = 0; i < SIZE_VN.size(); i++) {
                if (SIZE_VN.get(i) == dto.getSizeVn()) {
                    dto.setSizeUs(SIZE_US[i]);
                    dto.setSizeCm(SIZE_CM[i]);
                }
            }
        }
        return list;
    }

    @Override
    public OrderDetailDTO userGetDetailById(long id, long userId) {
        OrderDetailDTO order = orderRepository.userGetDetailById(id, userId);
        if (order == null) {
            return null;
        }

        if (order.getStatus() == ORDER_STATUS) {
            order.setStatusText("Chờ lấy hàng");
        } else if (order.getStatus() == DELIVERY_STATUS) {
            order.setStatusText("Đang giao hàng");
        } else if (order.getStatus() == COMPLETED_STATUS) {
            order.setStatusText("Đã giao hàng");
        } else if (order.getStatus() == CANCELED_STATUS) {
            order.setStatusText("Đơn hàng đã trả lại");
        } else if (order.getStatus() == RETURNED_STATUS) {
            order.setStatusText("Đơn hàng đã hủy");
        }

        for (int i = 0; i < SIZE_VN.size(); i++) {
            if (SIZE_VN.get(i) == order.getSizeVn()) {
                order.setSizeUs(SIZE_US[i]);
                order.setSizeCm(SIZE_CM[i]);
            }
        }

        return order;
    }

    @Override
    public void userCancelOrder(long id, long userId) {
        Optional<Order> rs = orderRepository.findById(id);
        if (rs.isEmpty()) {
            throw new NotFoundException("Đơn hàng không tồn tại");
        }
        Order order = rs.get();
        if (order.getBuyer().getId() != userId) {
            throw new BadRequestException("Bạn không phải chủ nhân đơn hàng");
        }
        if (order.getStatus() != ORDER_STATUS) {
            throw new BadRequestException("Trạng thái đơn hàng không phù hợp để hủy");
        }

        // Cập nhật trạng thái Hủy
        order.setStatus(CANCELED_STATUS);
        orderRepository.save(order);

        // QUAN TRỌNG: Hoàn lại số lượng vào kho
        productSizeRepository.plusProductBySize(order.getProduct().getId(), order.getSize(), order.getQuantity());
    }

    @Override
    public long getCountOrder() {
        return orderRepository.count();
    }

    public void statistic(long amount, int quantity, Order order) {
        Statistic statistic = statisticRepository.findByCreatedAT();
        if (statistic != null){
            statistic.setOrder(order);
            statistic.setSales(statistic.getSales() + amount);
            statistic.setQuantity(statistic.getQuantity() + quantity);
            statistic.setProfit(statistic.getSales() - (statistic.getQuantity() * order.getProduct().getPrice()));
            statisticRepository.save(statistic);
        }else {
            Statistic statistic1 = new Statistic();
            statistic1.setOrder(order);
            statistic1.setSales(amount);
            statistic1.setQuantity(quantity);
            statistic1.setProfit(amount - (quantity * order.getProduct().getPrice()));
            statistic1.setCreatedAt(new Timestamp(System.currentTimeMillis()));
            statisticRepository.save(statistic1);
        }
    }

    public void updateStatistic(long amount, int quantity, Order order) {
        Statistic statistic = statisticRepository.findByCreatedAT();
        if (statistic != null) {
            statistic.setOrder(order);
            statistic.setSales(statistic.getSales() - amount);
            statistic.setQuantity(statistic.getQuantity() - quantity);
            statistic.setProfit(statistic.getSales() - (statistic.getQuantity() * order.getProduct().getPrice()));
            statisticRepository.save(statistic);
        }
    }
}
